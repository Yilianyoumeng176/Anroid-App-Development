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
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class CameraFragment : Fragment() {

    private var previewView: PreviewView? = null
    private var overlayView: OverlayView? = null
    private var ivAlignedFace: ImageView? = null

    private lateinit var cameraExecutor: ExecutorService
    private lateinit var inferenceExecutor: ExecutorService
    private val maxInFlight = 2
    private val semaphore = Semaphore(maxInFlight)

    // JNI
    external fun initModel(assetManager: android.content.res.AssetManager): Boolean
    external fun detectFace(data: ByteArray, width: Int, height: Int): FloatArray?
    external fun initLiveness(assetManager: android.content.res.AssetManager): Boolean
    external fun checkLiveness(data: ByteArray, width: Int, height: Int): Float
    external fun initFaceRec(assetManager: android.content.res.AssetManager): Boolean
    external fun extractFeature(data: ByteArray): FloatArray?

    // ===== 静态照片检测（累积位移）=====
    private val recentRects = ArrayDeque<RectF>(45)
    private var lastRect: RectF? = null

    // ===== 动态假检测（关键点几何 std）=====
    private val keypointHistory = ArrayDeque<FloatArray>(15)

    // ===== 识别稳定性 =====
    private val recentSimilarities = ArrayDeque<Float>(10)
    private var confirmedMatchName: String? = null
    private var confirmedMatchScore = 0f
    private var matchFrameCount = 0

    // ===== 活体分数平滑 =====
    private val liveScoreHistory = mutableListOf<Float>()

    // ===== 阈值常量 =====
    private val STATIC_DRIFT_THRESHOLD = 100f     // 30 帧内总位移 < 此值 → 静态照片
    private val GEOMSTD_THRESHOLD = 0.04f         // geomStd < 此值 → 疑似照片（刚体运动）
    private val LIVENESS_THRESHOLD = 0.6f         // liveProb > 此值 → 真人
    private val MATCH_THRESHOLD = 0.45f
    private val CONFIRM_FRAMES = 3

    private val standardLandmarks = floatArrayOf(
        38.2946f, 51.6963f, 73.5318f, 51.5014f,
        56.0252f, 71.7366f, 41.5493f, 92.3655f, 70.7299f, 92.2041f
    )

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) startCamera()
        else Toast.makeText(context, "无相机权限", Toast.LENGTH_SHORT).show()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_camera, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        previewView = view.findViewById(R.id.previewView)
        overlayView = view.findViewById(R.id.overlayView)
        ivAlignedFace = view.findViewById(R.id.ivAlignedFace)

        cameraExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "CameraThread") }
        inferenceExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "InferenceThread") }

        val detSuccess = initModel(requireContext().assets)
        Log.d("CameraFragment", "检测模型加载: ${if (detSuccess) "成功" else "失败"}")

        val liveSuccess = initLiveness(requireContext().assets)
        Log.d("CameraFragment", "活体模型加载: ${if (liveSuccess) "成功" else "失败"}")

        val recSuccess = initFaceRec(requireContext().assets)
        Log.d("CameraFragment", "特征识别模型加载: ${if (recSuccess) "成功" else "失败"}")

        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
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
                        if (semaphore.tryAcquire()) {
                            MetricsManager.updateSemaphoreState(
                                semaphore.availablePermits(),
                                maxInFlight - semaphore.availablePermits()
                            )

                            val bitmap = imageProxy.toBitmap()
                            val matrix = Matrix()
                            matrix.postRotate(imageProxy.imageInfo.rotationDegrees.toFloat())
                            matrix.postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f)
                            val finalBitmap = Bitmap.createBitmap(
                                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
                            )

                            val w = finalBitmap.width
                            val h = finalBitmap.height
                            val byteBuffer = ByteBuffer.allocate(finalBitmap.byteCount)
                            finalBitmap.copyPixelsToBuffer(byteBuffer)
                            val bytes = byteBuffer.array()

                            imageProxy.close()

                            inferenceExecutor.execute {
                                try {
                                    processInferenceTask(bytes, w, h, finalBitmap)
                                } finally {
                                    semaphore.release()
                                    MetricsManager.updateSemaphoreState(
                                        semaphore.availablePermits(),
                                        maxInFlight - semaphore.availablePermits()
                                    )
                                }
                            }
                        } else {
                            MetricsManager.addDroppedFrame()
                            imageProxy.close()
                        }
                    }
                }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    preview,
                    imageAnalysis
                )
            } catch (exc: Exception) {
                Log.e("CameraFragment", "相机启动失败", exc)
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    private fun processInferenceTask(bytes: ByteArray, w: Int, h: Int, finalBitmap: Bitmap) {
        val startTime = System.currentTimeMillis()

        // ===== 1. 检测 =====
        val t1 = System.currentTimeMillis()
        val resultCoords = detectFace(bytes, w, h)
        val detectCost = System.currentTimeMillis() - t1

        if (resultCoords == null || resultCoords.size < 15) {
            activity?.runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                overlayView?.updateFaces(emptyList())
                ivAlignedFace?.setImageBitmap(null)
                lastRect = null
                recentRects.clear()
                keypointHistory.clear()
                liveScoreHistory.clear()
                recentSimilarities.clear()
                confirmedMatchName = null
                confirmedMatchScore = 0f
                matchFrameCount = 0
                currentFrameFeature = null
            }
            return
        }

        val coords = resultCoords.copyOfRange(0, 15)
        val rect = RectF(coords[0], coords[1], coords[2], coords[3])
        val score = coords[4]

        // ===== 2. 活体检测 =====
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

        // ===== 3. 活体分数平滑 =====
        liveScoreHistory.add(currentLiveScore)
        if (liveScoreHistory.size > 10) liveScoreHistory.removeAt(0)
        val avgLiveScore = liveScoreHistory.average().toFloat()

        // ===== 4. 静态照片检测（累积位移）=====
        val currentRect = RectF(coords[0], coords[1], coords[2], coords[3])
        recentRects.addLast(currentRect)
        while (recentRects.size > 45) recentRects.removeFirst()

        val isStaticPhoto = if (recentRects.size >= 45) {
            val first = recentRects.first()
            val last = recentRects.last()
            val totalDrift = abs(last.centerX() - first.centerX()) +
                    abs(last.centerY() - first.centerY())
            totalDrift < STATIC_DRIFT_THRESHOLD
        } else false
        lastRect = currentRect

        // ===== 5. 动态假检测（geomStd）=====
        val geometry = computeKeypointGeometry(coords)
        keypointHistory.addLast(geometry)
        while (keypointHistory.size > 15) keypointHistory.removeFirst()

        val geomStd = computeGeometryStd()
        // 数据够了才判定（>=15 帧）
        val isSuspiciousPhoto = false   // 暂不启用 geomStd 门控，只保留日志
        Log.d("DynamicFake", "geomStd=$geomStd suspicious=$isSuspiciousPhoto static=$isStaticPhoto")

        // ===== 6. 综合门控 =====
        val isLive = avgLiveScore > LIVENESS_THRESHOLD && !isStaticPhoto && !isSuspiciousPhoto

        // ===== 7. 识别（仅当 isLive）=====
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

                // 找最佳匹配
                var bestMatchName: String? = null
                var bestScore = 0f
                for ((name, savedFeature) in FaceRepository.registeredFaces) {
                    val similarity = cosineSimilarity(extractedFeature, savedFeature)
                    if (similarity > bestScore) {
                        bestScore = similarity
                        bestMatchName = name
                    }
                }

                // 相似度平滑
                recentSimilarities.addLast(bestScore)
                while (recentSimilarities.size > 5) recentSimilarities.removeFirst()
                val avgSim = recentSimilarities.average().toFloat()

                Log.d("RecogStability", "name=$bestMatchName rawSim=$bestScore avgSim=$avgSim confirm=$confirmedMatchName count=$matchFrameCount")

                // 阈值 0.55 + 连续 5 帧确认
                if (avgSim > MATCH_THRESHOLD && bestMatchName != null && recentSimilarities.size >= 5) {
                    if (confirmedMatchName == bestMatchName) {
                        // 同一人，稳定计数
                        matchFrameCount = min(matchFrameCount + 1, CONFIRM_FRAMES)
                        confirmedMatchScore = avgSim
                    } else {
                        // 候选新人，累计计数
                        matchFrameCount++
                        if (matchFrameCount >= CONFIRM_FRAMES) {
                            confirmedMatchName = bestMatchName
                            confirmedMatchScore = avgSim
                            matchFrameCount = 0
                        }
                    }
                } else {
                    // 低于阈值或数据不足，计数衰减
                    matchFrameCount = max(0, matchFrameCount - 1)
                    if (matchFrameCount == 0) {
                        confirmedMatchName = null
                        confirmedMatchScore = 0f
                    }
                }

                if (confirmedMatchName != null) {
                    identifyName = confirmedMatchName!!
                    matchScore = confirmedMatchScore
                }
            }
        } else {
            // 非活体：清空识别状态，防止"攻击样本污染已确认身份"
            recentSimilarities.clear()
            confirmedMatchName = null
            confirmedMatchScore = 0f
            matchFrameCount = 0
        }

        val totalCost = System.currentTimeMillis() - startTime
        MetricsManager.update(detectCost, liveCost, recCost, totalCost)

        // ===== 8. UI 更新 =====
        activity?.runOnUiThread {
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
                    isSuspiciousPhoto -> "疑似照片 (Spoof)"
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

    // ===== 关键点几何特征 =====
    private fun computeKeypointGeometry(coords: FloatArray): FloatArray {
        val leX = coords[5]; val leY = coords[6]
        val reX = coords[7]; val reY = coords[8]
        val noseX = coords[9]; val noseY = coords[10]
        val lmX = coords[11]; val lmY = coords[12]
        val rmX = coords[13]; val rmY = coords[14]

        val eyeDist = sqrt((reX - leX) * (reX - leX) + (reY - leY) * (reY - leY))
        if (eyeDist < 5f) return floatArrayOf(0f, 0f, 0f, 0f)

        val eyeMidX = (leX + reX) / 2f
        val eyeMidY = (leY + reY) / 2f
        val mouthMidX = (lmX + rmX) / 2f
        val mouthMidY = (lmY + rmY) / 2f

        val eyeNoseDist = sqrt((noseX - eyeMidX) * (noseX - eyeMidX) +
                (noseY - eyeMidY) * (noseY - eyeMidY)) / eyeDist
        val noseMouthDist = sqrt((noseX - mouthMidX) * (noseX - mouthMidX) +
                (noseY - mouthMidY) * (noseY - mouthMidY)) / eyeDist
        val mouthWidth = sqrt((rmX - lmX) * (rmX - lmX) +
                (rmY - lmY) * (rmY - lmY)) / eyeDist
        val eyeAngle = atan2((reY - leY).toDouble(), (reX - leX).toDouble()).toFloat()

        return floatArrayOf(eyeNoseDist, noseMouthDist, mouthWidth, eyeAngle)
    }

    private fun computeGeometryStd(): Float {
        if (keypointHistory.size < 10) return -1f
        var totalStd = 0f
        for (d in 0 until 4) {
            var sum = 0f; var sumSq = 0f
            for (g in keypointHistory) {
                sum += g[d]
                sumSq += g[d] * g[d]
            }
            val n = keypointHistory.size.toFloat()
            val mean = sum / n
            val variance = (sumSq / n - mean * mean).coerceAtLeast(0f)
            totalStd += sqrt(variance)
        }
        return totalStd / 4f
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
        // ★ 3 点相似变换：左眼、右眼、鼻子
        // Android setPolyToPoly 最多 4 点，5 点必抛 IllegalArgumentException 走兜底
        val detectedLandmarks = floatArrayOf(
            coords[5], coords[6],   // 左眼
            coords[7], coords[8],   // 右眼
            coords[9], coords[10]   // 鼻子
        )
        val standardLandmarks3 = floatArrayOf(
            38.2946f, 51.6963f,     // 标准模板左眼
            73.5318f, 51.5014f,     // 标准模板右眼
            56.0252f, 71.7366f      // 标准模板鼻子
        )
        val matrix = Matrix()
        try {
            matrix.setPolyToPoly(detectedLandmarks, 0, standardLandmarks3, 0, 3)
            Log.d("Align", "3点对齐成功")
        } catch (e: Exception) {
            Log.e("Align", "3点对齐失败，走兜底", e)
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
            context?.let { ctx ->
                ProcessCameraProvider.getInstance(ctx).get().unbindAll()
            }
        } catch (e: Exception) {
            Log.e("CameraFragment", "解绑相机失败", e)
        }
        previewView = null
        overlayView = null
        ivAlignedFace = null

        cameraExecutor.shutdown()
        inferenceExecutor.shutdown()
    }

    companion object {
        init { System.loadLibrary("native-lib") }

        var currentFrameFeature: FloatArray? = null
    }
}