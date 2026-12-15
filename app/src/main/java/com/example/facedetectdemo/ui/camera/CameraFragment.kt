package com.example.facedetectdemo.ui.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.facedetectdemo.R
import com.example.facedetectdemo.data.FaceRepository
import com.example.facedetectdemo.data.local.MetricsManager
import com.example.facedetectdemo.data.real.RealInferenceEngine
import com.example.facedetectdemo.domain.model.FaceResult
import com.example.facedetectdemo.domain.model.LivenessClass
import com.example.facedetectdemo.domain.model.LivenessSmoothedResult
import kotlinx.coroutines.launch
import java.io.File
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
    private var tvLiveness: TextView? = null
    private var tvBanner: TextView? = null

    private val viewModel: CameraViewModel by viewModels()

    private lateinit var cameraExecutor: ExecutorService
    private lateinit var inferenceExecutor: ExecutorService
    private var maxInFlight = 2
    private var semaphore = Semaphore(maxInFlight)

    // JNI：检测 & 识别（Fragment 路径）
    external fun initModel(assetManager: android.content.res.AssetManager): Boolean
    external fun detectFace(data: ByteArray, width: Int, height: Int): FloatArray?
    external fun initFaceRec(assetManager: android.content.res.AssetManager): Boolean
    external fun extractFeature(data: ByteArray): FloatArray?

    // 活体引擎（NativeLib 路径）
    private var realEngine: RealInferenceEngine? = null

    // 防静态照片
    private var lastRect: RectF? = null
    private var staticFrameCount = 0

    // UI 节流
    private var lastLivenessUiMs = 0L

    // 5 关键点对齐的标准坐标（112×112 ArcFace 模板）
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
        tvLiveness = view.findViewById(R.id.tvLiveness)
        tvBanner = view.findViewById(R.id.tvBanner)

        maxInFlight = preferredMaxInFlight
        semaphore = Semaphore(maxInFlight)

        cameraExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "CameraThread")
        }
        val threads = preferredInferenceThreads
        inferenceExecutor = if (threads <= 1) {
            Executors.newSingleThreadExecutor { r -> Thread(r, "InferenceThread") }
        } else {
            Executors.newFixedThreadPool(threads) { r ->
                Thread(r, "InferenceThread-${r.hashCode()}")
            }
        }

        viewModel.setInferenceThreads(threads)
        viewModel.setMaxInFlight(maxInFlight)

        // 检测 & 识别模型
        initModel(requireContext().assets)
        val recSuccess = initFaceRec(requireContext().assets)
        Log.d("CameraFragment", "特征识别模型加载: ${if (recSuccess) "成功" else "失败"}")

        // 活体引擎
        try {
            val liveParamPath = copyAssetToFiles("live.param")
            val liveBinPath = copyAssetToFiles("live.bin")
            realEngine = RealInferenceEngine(liveParamPath, liveBinPath, 2)
            val liveReady = realEngine?.init() == true
            Log.d("CameraFragment", "活体模型加载: ${if (liveReady) "成功" else "失败"}")
        } catch (e: Exception) {
            Log.e("CameraFragment", "活体模型初始化失败", e)
        }

        // 订阅 ViewModel
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.livenessResult.collect { r -> renderLiveness(r) }
                viewModel.banner.collect { msg ->
                    tvBanner?.text = msg ?: ""
                    tvBanner?.visibility = if (msg.isNullOrEmpty()) View.GONE else View.VISIBLE
                }
            }
        }

        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun copyAssetToFiles(assetName: String): String {
        val outFile = File(requireContext().filesDir, assetName)
        if (!outFile.exists() || outFile.length() == 0L) {
            requireContext().assets.open(assetName).use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return outFile.absolutePath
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
                .also { it.setAnalyzer(cameraExecutor) { imageProxy ->
                    if (semaphore.tryAcquire()) {
                        MetricsManager.updateSemaphoreState(
                            semaphore.availablePermits(),
                            maxInFlight - semaphore.availablePermits()
                        )


                        val bitmap = imageProxy.toBitmap()
                        val px = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                        Log.d("CameraBitmap", "config=${bitmap.config} centerR=${(px shr 16) and 0xFF} G=${(px shr 8) and 0xFF} B=${px and 0xFF}")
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

        // 1. 检测
        val t1 = System.currentTimeMillis()
        val resultCoords = detectFace(bytes, w, h)
        val detectCost = System.currentTimeMillis() - t1

        if (resultCoords == null || resultCoords.size < 15) {
            requireActivity().runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                overlayView?.updateFaces(emptyList())
                ivAlignedFace?.setImageBitmap(null)
                lastRect = null
                staticFrameCount = 0
                realEngine?.resetSmoother()
                currentFrameFeature = null
                viewModel.clearForNoFace()
            }
            return
        }

        val coords = resultCoords.copyOfRange(0, 15)
        val rect = RectF(coords[0], coords[1], coords[2], coords[3])
        // ⚠️ 修复：score 在 index 4（不是 14）
        val score = coords[4]

        val faceCount = resultCoords.size / 15
        val multiFaceHint = if (faceCount > 1) {
            "检测到 $faceCount 张人脸，仅处理第一张 ${String.format("%.2f", score)}"
        } else null

        // 2. 活体三分类（2.7x 扩展裁剪）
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

        val smoothed = realEngine?.runLiveness(scaledLive)
        val liveCost = System.currentTimeMillis() - t2

        if (smoothed == null) {
            Log.w("CameraFragment", "活体推理失败")
            requireActivity().runOnUiThread {
                if (!isAdded) return@runOnUiThread
                // 即使活体失败也画框，让用户知道检测到了脸
                val landmarks = mutableListOf<PointF>()
                for (i in 0 until 5) {
                    val px = coords[5 + i * 2]
                    val py = coords[6 + i * 2]
                    landmarks.add(mapPointToPreviewView(px, py, w, h))
                }
                val faceResult = FaceResult(
                    bbox = mapRectToPreviewView(rect, w, h),
                    landmarks = landmarks,
                    detectScore = score,
                    livenessScore = 0f,
                    isLive = false,
                    matchName = "活体模型未就绪"
                )
                overlayView?.updateFaces(listOf(faceResult))
                viewModel.postBanner("活体模型未就绪")
            }
            return
        }

        // 3. 防静态照片
        val currentRect = RectF(coords[0], coords[1], coords[2], coords[3])
        if (lastRect != null) {
            val dx = abs(currentRect.centerX() - lastRect!!.centerX())
            val dy = abs(currentRect.centerY() - lastRect!!.centerY())
            val widthChange = abs(currentRect.width() - lastRect!!.width())
            if (dx < 10f && dy < 10f && widthChange < 10f) staticFrameCount++
            else staticFrameCount = 0
        }
        lastRect = currentRect
        val isStaticPhoto = staticFrameCount > 25

        val isLive = smoothed.isLive && !isStaticPhoto

        // 4. 对齐 + 识别（仅在活体通过时）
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
            val rawFeature = extractFeature(recBytes)
            val extractedFeature = rawFeature?.let { f ->
                var norm = 0f
                for (v in f) norm += v * v
                norm = sqrt(norm)
                if (norm < 1e-6f) null
                else FloatArray(f.size) { f[it] / norm }
            }

            recCost = System.currentTimeMillis() - t3
            Log.d("CameraFragment", "extractFeature 返回: ${extractedFeature?.size ?: "null"}")

            if (extractedFeature != null) {
                currentFrameFeature = extractedFeature

                var bestMatchName: String? = null
                var bestScore = 0f
                for ((name, savedFeature) in FaceRepository.registeredFaces) {
                    val similarity = cosineSimilarity(extractedFeature, savedFeature)
                    Log.d("FaceMatch", "$identifyName vs $name → sim=$similarity")   // 加这行
                    if (similarity > bestScore) {
                        bestScore = similarity
                        bestMatchName = name
                    }
                }
                if (bestScore >  0.45f) {
                    identifyName = bestMatchName ?: "未知"
                    matchScore = bestScore
                }
            }
        }

        val totalCost = System.currentTimeMillis() - startTime
        MetricsManager.update(detectCost, liveCost, recCost, totalCost)

        // 5. UI 更新（主线程）
        requireActivity().runOnUiThread {
            if (!isAdded || view == null) return@runOnUiThread

            viewModel.postLiveness(smoothed)

            val banner = buildString {
                if (multiFaceHint != null) append(multiFaceHint)
                if (!isLive) {
                    if (isNotEmpty()) append(" | ")
                    if (isStaticPhoto) {
                        append("检测到静态照片")
                    } else {
                        val type = when (smoothed.attackType) {
                            LivenessClass.PRINT -> "打印"
                            LivenessClass.REPLAY -> "屏幕重放"
                            else -> "攻击"
                        }
                        append("活体不通过：$type 风险 ${String.format("%.2f", smoothed.attackRisk)}")
                    }
                }
            }.ifEmpty { null }
            viewModel.postBanner(banner)

            try {
                ivAlignedFace?.setImageBitmap(alignedFace)

                // ★★★ 画检测框 — 关键修复 ★★★
                val landmarks = mutableListOf<PointF>()
                for (i in 0 until 5) {
                    val px = coords[5 + i * 2]
                    val py = coords[6 + i * 2]
                    landmarks.add(mapPointToPreviewView(px, py, w, h))
                }

                val statusText = when {
                    isStaticPhoto -> "检测到静态照片!"
                    !isLive -> {
                        val type = when (smoothed.attackType) {
                            LivenessClass.PRINT -> "打印"
                            LivenessClass.REPLAY -> "屏幕重放"
                            else -> "攻击"
                        }
                        "攻击 ($type)"
                    }
                    identifyName != "未知 (Unknown)" ->
                        "$identifyName (${String.format("%.2f", matchScore)})"
                    else -> "真人, 未注册"
                }

                val faceResult = FaceResult(
                    bbox = mapRectToPreviewView(rect, w, h),
                    landmarks = landmarks,
                    detectScore = score,
                    livenessScore = smoothed.liveProb,
                    isLive = isLive,
                    matchName = statusText
                )
                overlayView?.updateFaces(listOf(faceResult))
            } catch (e: Exception) {
                Log.e("CameraFragment", "UI 渲染异常", e)
            }
        }
    }

    private fun renderLiveness(r: LivenessSmoothedResult?) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLivenessUiMs < 200L) return
        lastLivenessUiMs = now

        val tv = tvLiveness ?: return
        if (r == null) {
            tv.text = "活体: --"
            tv.setTextColor(Color.WHITE)
            return
        }
        if (r.isLive) {
            tv.text = "活体 %.2f (真人)".format(r.liveProb)
            tv.setTextColor(Color.parseColor("#4CAF50"))
        } else {
            val type = when (r.attackType) {
                LivenessClass.PRINT -> "打印"
                LivenessClass.REPLAY -> "屏幕重放"
                else -> "攻击"
            }
            tv.text = "活体 %.2f | 风险: %s %.2f".format(r.liveProb, type, r.attackRisk)
            tv.setTextColor(Color.parseColor("#F44336"))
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
        return if (norm1 == 0.0f || norm2 == 0.0f) 0.0f
        else (dotProduct / (sqrt(norm1) * sqrt(norm2)))
    }

    private fun alignFace(srcBitmap: Bitmap, coords: FloatArray): Bitmap {
        // 3 点相似变换（左眼、右眼、鼻子）
        // 原因：Android 的 Matrix.setPolyToPoly 最多支持 4 个点，5 点必抛 IllegalArgumentException
        // 3 点 = 相似变换（rotation + scale + translation），对 ArcFace 对齐已经足够
        val src = floatArrayOf(
            coords[5], coords[6],      // 左眼
            coords[7], coords[8],      // 右眼
            coords[9], coords[10]      // 鼻子
        )
        val dst = floatArrayOf(
            38.2946f, 51.6963f,        // 标准模板左眼
            73.5318f, 51.5014f,        // 标准模板右眼
            56.0252f, 71.7366f         // 标准模板鼻子
        )
        val matrix = Matrix()
        val ok = matrix.setPolyToPoly(src, 0, dst, 0, 3)
        if (!ok) {
            Log.e("Align", "setPolyToPoly 3点失败，走兜底")
            return cropByBoundingBox(srcBitmap, coords)
        }
        val alignedBitmap = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(alignedBitmap)
        canvas.drawColor(android.graphics.Color.DKGRAY)
        canvas.drawBitmap(srcBitmap, matrix, android.graphics.Paint())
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
        tvLiveness = null
        tvBanner = null

        cameraExecutor.shutdown()
        inferenceExecutor.shutdown()
        realEngine?.release()
    }

    companion object {
        init { System.loadLibrary("native-lib") }

        @Volatile
        var currentFrameFeature: FloatArray? = null

        @Volatile
        private var preferredInferenceThreads: Int = 1

        @Volatile
        private var preferredMaxInFlight: Int = 2

        @JvmStatic
        fun setInferenceThreads(n: Int) { preferredInferenceThreads = n.coerceIn(1, 4) }

        @JvmStatic
        fun setMaxInFlight(n: Int) { preferredMaxInFlight = n.coerceIn(1, 8) }

        @JvmStatic
        fun getPreferredInferenceThreads(): Int = preferredInferenceThreads

        @JvmStatic
        fun getPreferredMaxInFlight(): Int = preferredMaxInFlight
    }
}