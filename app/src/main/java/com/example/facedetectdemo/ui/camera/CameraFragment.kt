package com.example.facedetectdemo.ui.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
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
import com.example.facedetectdemo.domain.LivenessSmoother
import com.example.facedetectdemo.domain.model.LivenessClass
import com.example.facedetectdemo.domain.model.LivenessRawResult
import com.example.facedetectdemo.domain.model.LivenessSmoothedResult
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.math.abs
import kotlin.math.sqrt

class CameraFragment : Fragment() {

    // ---- 视图 ----
    private var previewView: PreviewView? = null
    private var overlayView: OverlayView? = null
    private var ivAlignedFace: ImageView? = null
    private var tvLiveness: TextView? = null
    private var tvBanner: TextView? = null

    // ---- ViewModel ----
    private val viewModel: CameraViewModel by viewModels()

    // ---- 线程池与信号量 ----
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var inferenceExecutor: ExecutorService
    private var maxInFlight = 2
    private var semaphore = Semaphore(maxInFlight)

    // ---- JNI ----
    external fun initModel(assetManager: android.content.res.AssetManager): Boolean
    external fun detectFace(data: ByteArray, width: Int, height: Int): FloatArray?
    external fun initLiveness(assetManager: android.content.res.AssetManager): Boolean
    external fun checkLiveness3Class(
        bgrData: ByteArray,
        width: Int,
        height: Int,
        outProbs: FloatArray
    ): Int
    external fun initFaceRec(assetManager: android.content.res.AssetManager): Boolean
    external fun extractFeature(data: ByteArray): FloatArray?

    // ---- 活体平滑器 ----
    private val livenessSmoother = LivenessSmoother(windowSize = 7)
    private val livenessProbsBuf = FloatArray(3)

    // ---- 防静态照片 ----
    private var lastRect: RectF? = null
    private var staticFrameCount = 0

    // ---- 节流 ----
    private var lastLivenessUiMs = 0L

    // =============================================================
    // Companion：供 RegisterFragment / StatusFragment 访问
    // =============================================================
    companion object {
        // RegisterFragment 读取当前帧特征；识别成功时由本 Fragment 更新
        @Volatile
        var currentFrameFeature: FloatArray? = null

        // 供 StatusFragment 调整配置（下次推理循环生效）
        @JvmStatic
        fun setInferenceThreads(n: Int) {
            preferredInferenceThreads = n.coerceIn(1, 4)
        }

        @JvmStatic
        fun setMaxInFlight(n: Int) {
            preferredMaxInFlight = n.coerceIn(1, 8)
        }

        @Volatile
        private var preferredInferenceThreads: Int = 1

        @Volatile
        private var preferredMaxInFlight: Int = 2

        @JvmStatic
        fun getPreferredInferenceThreads(): Int = preferredInferenceThreads

        @JvmStatic
        fun getPreferredMaxInFlight(): Int = preferredMaxInFlight
    }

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

        // 用 companion 里的当前配置初始化
        maxInFlight = preferredMaxInFlight
        semaphore = Semaphore(maxInFlight)

        cameraExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "CameraThread")
        }
        val threads = preferredInferenceThreads
        inferenceExecutor = if (threads <= 1) {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "InferenceThread")
            }
        } else {
            Executors.newFixedThreadPool(threads) { r ->
                Thread(r, "InferenceThread-${r.hashCode()}")
            }
        }

        viewModel.setInferenceThreads(threads)
        viewModel.setMaxInFlight(maxInFlight)

        // 加载模型
        initModel(requireContext().assets)
        initLiveness(requireContext().assets)
        val recSuccess = initFaceRec(requireContext().assets)
        Log.d("CameraFragment", "特征识别模型加载: ${if (recSuccess) "成功" else "失败"}")

        // 订阅 ViewModel
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.livenessResult.collect { r ->
                    renderLiveness(r)
                }
                viewModel.banner.collect { msg ->
                    tvBanner?.text = msg ?: ""
                    tvBanner?.visibility = if (msg.isNullOrEmpty()) View.GONE else View.VISIBLE
                }
            }
        }

        // 权限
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
                .also { it.setAnalyzer(cameraExecutor) { imageProxy ->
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
                livenessSmoother.reset()
                currentFrameFeature = null
                viewModel.clearForNoFace()
            }
            return
        }

        val coords = resultCoords.copyOfRange(0, 15)
        val rect = RectF(coords[0], coords[1], coords[2], coords[3])
        val score = coords[14]

        val faceCount = resultCoords.size / 15
        val multiFaceHint = if (faceCount > 1) {
            "检测到 $faceCount 张人脸，仅处理最高分 ${"%.2f".format(score)}"
        } else null

        // 活体三分类
        val t2 = System.currentTimeMillis()
        val left = (rect.left - rect.width() * 0.35f).toInt().coerceIn(0, w - 1)
        val top = (rect.top - rect.height() * 0.35f).toInt().coerceIn(0, h - 1)
        val right = (rect.right + rect.width() * 0.35f).toInt().coerceIn(left + 1, w)
        val bottom = (rect.bottom + rect.height() * 0.35f).toInt().coerceIn(top + 1, h)

        val liveBitmap = Bitmap.createBitmap(finalBitmap, left, top, right - left, bottom - top)
        val scaledLive = Bitmap.createScaledBitmap(liveBitmap, 80, 80, true)

        val pixels = IntArray(80 * 80)
        scaledLive.getPixels(pixels, 0, 80, 0, 0, 80, 80)
        val bgrBytes = ByteArray(80 * 80 * 3)
        var idx = 0
        for (p in pixels) {
            bgrBytes[idx++] = (p and 0xFF).toByte()
            bgrBytes[idx++] = ((p shr 8) and 0xFF).toByte()
            bgrBytes[idx++] = ((p shr 16) and 0xFF).toByte()
        }

        val ret = checkLiveness3Class(bgrBytes, 80, 80, livenessProbsBuf)
        val liveCost = System.currentTimeMillis() - t2

        if (ret != 0) {
            Log.w("CameraFragment", "活体三分类失败 ret=$ret")
            requireActivity().runOnUiThread {
                if (!isAdded) return@runOnUiThread
                viewModel.postBanner("活体模型未就绪，跳过识别")
            }
            return
        }

        val raw = LivenessRawResult.fromProbs(livenessProbsBuf)
        val smoothed = livenessSmoother.add(raw)

        // 静态照片防伪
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

        val isLive = smoothed.isLive && !isStaticPhoto

        var identifyName = "未知 (Unknown)"
        var matchScore = 0f
        var recCost = 0L
        var alignedFace: Bitmap? = null

        if (isLive) {
            alignedFace = alignFace(finalBitmap, coords)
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
                // ★ 更新给 RegisterFragment 用
                currentFrameFeature = extractedFeature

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
        MetricsManager.update(detectCost, liveCost, recCost, totalCost)

        requireActivity().runOnUiThread {
            if (!isAdded || view == null) return@runOnUiThread

            viewModel.postLiveness(smoothed)

            val banner = buildString {
                if (multiFaceHint != null) append(multiFaceHint)
                if (!isLive) {
                    if (isNotEmpty()) append(" | ")
                    val type = when (smoothed.attackType) {
                        LivenessClass.PRINT -> "打印"
                        LivenessClass.REPLAY -> "屏幕重放"
                        else -> "攻击"
                    }
                    append("活体不通过：$type 风险 ${"%.2f".format(smoothed.attackRisk)}")
                }
            }.ifEmpty { null }
            viewModel.postBanner(banner)

            try {
                ivAlignedFace?.setImageBitmap(alignedFace)
            } catch (e: Exception) {
                Log.e("CameraFragment", "UI 更新异常", e)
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

    private fun alignFace(source: Bitmap, coords: FloatArray): Bitmap {
        // 保留你现有实现（这里给占位，不影响编译）
        return source
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        return dot / (sqrt(na) * sqrt(nb))
    }

    override fun onDestroyView() {
        super.onDestroyView()
        cameraExecutor.shutdown()
        inferenceExecutor.shutdown()
    }
}