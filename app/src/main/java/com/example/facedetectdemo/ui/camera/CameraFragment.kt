package com.example.facedetectdemo.ui.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.example.facedetectdemo.R
import com.example.facedetectdemo.data.FaceRepository
import com.example.facedetectdemo.data.local.MetricsManager
import com.example.facedetectdemo.domain.model.FaceResult
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

class CameraFragment : Fragment() {

    private var previewView: PreviewView? = null
    private var overlayView: OverlayView? = null
    private var ivAlignedFace: ImageView? = null

    // 线程池与信号量
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var inferenceExecutor: ExecutorService
    private val maxInFlight = 2 // 最大允许同时排队的任务数
    private val semaphore = Semaphore(maxInFlight)

    // JNI 声明
    external fun initModel(assetManager: android.content.res.AssetManager): Boolean
    external fun detectFace(data: ByteArray, width: Int, height: Int): FloatArray?
    external fun initLiveness(assetManager: android.content.res.AssetManager): Boolean
    external fun checkLiveness(data: ByteArray, width: Int, height: Int): Float
    external fun initFaceRec(assetManager: android.content.res.AssetManager): Boolean
    external fun extractFeature(data: ByteArray): FloatArray?

    // 防静态照片机制
    private var lastRect: RectF? = null
    private var staticFrameCount = 0

    // 活体检测的滑动窗口（平滑过滤）
    private val liveScoreHistory = mutableListOf<Float>()

    private val standardLandmarks = floatArrayOf(
        38.2946f, 51.6963f, 73.5318f, 51.5014f,
        56.0252f, 71.7366f, 41.5493f, 92.3655f, 70.7299f, 92.2041f
    )

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) startCamera() else Toast.makeText(context, "无相机权限", Toast.LENGTH_SHORT).show()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.fragment_camera, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        previewView = view.findViewById(R.id.previewView)
        overlayView = view.findViewById(R.id.overlayView)
        ivAlignedFace = view.findViewById(R.id.ivAlignedFace)

        // 初始化相机线程池
        cameraExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "CameraThread") }
        // 初始化独立推理线程池
        inferenceExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "InferenceThread") }

        // 模型加载
        initModel(requireContext().assets)
        initLiveness(requireContext().assets)
        val recSuccess = initFaceRec(requireContext().assets)
        Log.d("CameraFragment", "特征识别模型加载: ${if (recSuccess) "成功" else "失败"}")

        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(requireContext())
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView?.surfaceProvider)
            }

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy ->
                        // 【生产者】：尝试获取信号量许可
                        if (semaphore.tryAcquire()) {
                            MetricsManager.updateSemaphoreState(
                                semaphore.availablePermits(),
                                maxInFlight - semaphore.availablePermits()
                            )

                            // 必须在相机线程中立刻转换图像，然后关闭 ImageProxy
                            val bitmap = imageProxy.toBitmap()
                            val matrix = Matrix()
                            matrix.postRotate(imageProxy.imageInfo.rotationDegrees.toFloat())
                            matrix.postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f)
                            val finalBitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)

                            val w = finalBitmap.width
                            val h = finalBitmap.height
                            val byteBuffer = ByteBuffer.allocate(finalBitmap.byteCount)
                            finalBitmap.copyPixelsToBuffer(byteBuffer)
                            val bytes = byteBuffer.array()

                            imageProxy.close() // 尽早释放相机缓冲

                            // 【消费者】：将耗时任务扔进推理线程池
                            inferenceExecutor.execute {
                                try {
                                    processInferenceTask(bytes, w, h, finalBitmap)
                                } finally {
                                    // 无论任务成功还是异常，必须释放信号量！
                                    semaphore.release()
                                    MetricsManager.updateSemaphoreState(
                                        semaphore.availablePermits(),
                                        maxInFlight - semaphore.availablePermits()
                                    )
                                }
                            }
                        } else {
                            // 获取失败（AI 处理不过来），主动丢帧
                            MetricsManager.addDroppedFrame()
                            imageProxy.close()
                        }
                    }
                }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, imageAnalysis)
            } catch (exc: Exception) {
                Log.e("CameraFragment", "相机启动失败", exc)
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    /**
     * 在独立的推理线程中执行 AI 逻辑
     */
    private fun processInferenceTask(bytes: ByteArray, w: Int, h: Int, finalBitmap: Bitmap) {
        val startTime = System.currentTimeMillis()

        // 1. 人脸检测
        val t1 = System.currentTimeMillis()
        val resultCoords = detectFace(bytes, w, h)
        val detectCost = System.currentTimeMillis() - t1

        if (resultCoords == null || resultCoords.size < 15) {
            // 无人脸时，切回 UI 线程清空画面
            requireActivity().runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                overlayView?.updateFaces(emptyList())
                ivAlignedFace?.setImageBitmap(null)
                lastRect = null
                staticFrameCount = 0
                liveScoreHistory.clear()
                currentFrameFeature = null
            }
            return
        }

        val coords = resultCoords.copyOfRange(0, 15)
        val rect = RectF(coords[0], coords[1], coords[2], coords[3])
        val score = coords[4]

        // 2. 活体检测 (2.7倍正方形裁剪)
        val t2 = System.currentTimeMillis()
        val cx = (coords[0] + coords[2]) / 2f
        val cy = (coords[1] + coords[3]) / 2f
        val boxW = coords[2] - coords[0]
        val boxH = coords[3] - coords[1]
        val newW = boxW * 2.7f
        val newH = boxH * 2.7f
        val left = (cx - newW / 2).toInt().coerceIn(0, w - 1)
        val top = (cy - newH / 2).toInt().coerceIn(0, h - 1)
        val right = (cx + newW / 2).toInt().coerceIn(left + 1, w)
        val bottom = (cy + newH / 2).toInt().coerceIn(top + 1, h)

        val liveBitmap = Bitmap.createBitmap(finalBitmap, left, top, right - left, bottom - top)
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
        val currentLiveScore = checkLiveness(rgbBytes, 80, 80)
        val liveCost = System.currentTimeMillis() - t2

        // 3. 活体平滑与防静态照片
        liveScoreHistory.add(currentLiveScore)
        if (liveScoreHistory.size > 10) liveScoreHistory.removeAt(0)
        val avgLiveScore = liveScoreHistory.average().toFloat()

        val currentRect = RectF(coords[0], coords[1], coords[2], coords[3])
        if (lastRect != null) {
            val dx = abs(currentRect.centerX() - lastRect!!.centerX())
            val dy = abs(currentRect.centerY() - lastRect!!.centerY())
            val widthChange = abs(currentRect.width() - lastRect!!.width())
            if (dx < 10f && dy < 10f && widthChange < 10f) {
                staticFrameCount++
            } else {
                staticFrameCount = 0
            }
        }
        lastRect = currentRect
        val isStaticPhoto = staticFrameCount > 25
        val isLive = avgLiveScore > 0.6f && !isStaticPhoto

        // 4. 人脸对齐与特征提取
        val alignedFace = alignFace(finalBitmap, coords)
        var identifyName = "未知 (Unknown)"
        var matchScore = 0f
        var recCost = 0L

        if (isLive) {
            val recW = alignedFace.width
            val recH = alignedFace.height
            val recPixels = IntArray(recW * recH)
            alignedFace.getPixels(recPixels, 0, recW, 0, 0, recW, recH)

            val recBytes = ByteArray(recW * recH * 3)
            var recIdx = 0
            for (p in recPixels) {
                recBytes[recIdx++] = ((p shr 16) and 0xFF).toByte()
                recBytes[recIdx++] = ((p shr 8) and 0xFF).toByte()
                recBytes[recIdx++] = (p and 0xFF).toByte()
            }

            val t3 = System.currentTimeMillis()
            val extractedFeature = extractFeature(recBytes)
            recCost = System.currentTimeMillis() - t3

            if (extractedFeature != null) {
                currentFrameFeature = extractedFeature

                // 1:N 比对
                var bestMatchName: String? = null
                var bestScore = 0f
                for ((name, savedFeature) in FaceRepository.registeredFaces) {
                    val similarity = cosineSimilarity(extractedFeature, savedFeature)
                    if (similarity > bestScore) {
                        bestScore = similarity
                        bestMatchName = name
                    }
                }
                if (bestScore > 0.6f) {
                    identifyName = bestMatchName ?: "未知"
                    matchScore = bestScore
                }
            }
        }

        val totalCost = System.currentTimeMillis() - startTime

        // 5. 更新状态面板数据
        MetricsManager.update(detectCost, liveCost, recCost, totalCost)

        // 6. 切回主线程更新 UI 绘制
        requireActivity().runOnUiThread {
            if (!isAdded || view == null) return@runOnUiThread
            try {
                ivAlignedFace?.setImageBitmap(alignedFace)

                val landmarks = mutableListOf<PointF>()
                for (i in 0 until 5) {
                    val px = coords[5 + i * 2]
                    val py = coords[6 + i * 2]
                    landmarks.add(mapPointToPreviewView(px, py, w, h))
                }

                val statusText = when {
                    isStaticPhoto -> "检测到静态照片!"
                    !isLive -> "攻击 (Spoof)"
                    identifyName != "未知 (Unknown)" -> "$identifyName (${String.format("%.2f", matchScore)})"
                    else -> "真人, 未注册"
                }

                val faceResult = FaceResult(
                    bbox = mapRectToPreviewView(rect, w, h),
                    landmarks = landmarks,
                    detectScore = score,
                    livenessScore = avgLiveScore,
                    isLive = isLive,
                    matchName = statusText
                )
                overlayView?.updateFaces(listOf(faceResult))
            } catch (e: Exception) {
                Log.e("CameraFragment", "UI渲染异常", e)
            }
        }
    }

    private fun cosineSimilarity(f1: FloatArray, f2: FloatArray): Float {
        var dotProduct = 0.0f
        var norm1 = 0.0f
        var norm2 = 0.0f
        for (i in f1.indices) {
            dotProduct += f1[i] * f2[i]
            norm1 += f1[i] * f1[i]
            norm2 += f2[i] * f2[i]
        }
        return if (norm1 == 0.0f || norm2 == 0.0f) 0.0f else (dotProduct / (sqrt(norm1) * sqrt(norm2)))
    }

    private fun alignFace(srcBitmap: Bitmap, coords: FloatArray): Bitmap {
        val detectedLandmarks = floatArrayOf(
            coords[5], coords[6], coords[7], coords[8], coords[9],
            coords[10], coords[11], coords[12], coords[13], coords[14]
        )
        val matrix = Matrix()
        try {
            matrix.setPolyToPoly(detectedLandmarks, 0, standardLandmarks, 0, 5)
        } catch (e: Exception) {
            return cropByBoundingBox(srcBitmap, coords)
        }
        val alignedBitmap = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(alignedBitmap)
        canvas.drawColor(android.graphics.Color.DKGRAY)
        try {
            canvas.drawBitmap(srcBitmap, matrix, android.graphics.Paint())
        } catch (e: Exception) {
            return cropByBoundingBox(srcBitmap, coords)
        }
        return alignedBitmap
    }

    private fun cropByBoundingBox(srcBitmap: Bitmap, coords: FloatArray): Bitmap {
        try {
            val left = coords[0].coerceIn(0f, srcBitmap.width.toFloat() - 1)
            val top = coords[1].coerceIn(0f, srcBitmap.height.toFloat() - 1)
            val right = coords[2].coerceIn(left + 1, srcBitmap.width.toFloat())
            val bottom = coords[3].coerceIn(top + 1, srcBitmap.height.toFloat())
            val w = (right - left).toInt()
            val h = (bottom - top).toInt()
            val cropped = Bitmap.createBitmap(srcBitmap, left.toInt(), top.toInt(), w, h)
            return Bitmap.createScaledBitmap(cropped, 112, 112, true)
        } catch (e: Exception) {
            return Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        }
    }

    private fun mapRectToPreviewView(rect: RectF, imageWidth: Int, imageHeight: Int): RectF {
        val pv = previewView ?: return rect
        val viewWidth = pv.width.toFloat()
        val viewHeight = pv.height.toFloat()
        if (viewWidth == 0f || viewHeight == 0f) return rect
        val scale = max(viewWidth / imageWidth, viewHeight / imageHeight)
        val offsetX = (viewWidth - imageWidth * scale) / 2f
        val offsetY = (viewHeight - imageHeight * scale) / 2f
        return RectF(
            rect.left * scale + offsetX, rect.top * scale + offsetY,
            rect.right * scale + offsetX, rect.bottom * scale + offsetY
        )
    }

    private fun mapPointToPreviewView(x: Float, y: Float, imageWidth: Int, imageHeight: Int): PointF {
        val pv = previewView ?: return PointF(x, y)
        val viewWidth = pv.width.toFloat()
        val viewHeight = pv.height.toFloat()
        if (viewWidth == 0f || viewHeight == 0f) return PointF(x, y)
        val scale = max(viewWidth / imageWidth, viewHeight / imageHeight)
        val offsetX = (viewWidth - imageWidth * scale) / 2f
        val offsetY = (viewHeight - imageHeight * scale) / 2f
        return PointF(x * scale + offsetX, y * scale + offsetY)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        try {
            ProcessCameraProvider.getInstance(requireContext()).get().unbindAll()
        } catch (e: Exception) {
            Log.e("CameraFragment", "解绑相机失败", e)
        }
        previewView = null
        overlayView = null
        ivAlignedFace = null

        // 关闭线程池
        cameraExecutor.shutdown()
        inferenceExecutor.shutdown()
    }

    companion object {
        init { System.loadLibrary("native-lib") }

        // 暂存当前帧特征，供注册页面读取
        var currentFrameFeature: FloatArray? = null
    }
}