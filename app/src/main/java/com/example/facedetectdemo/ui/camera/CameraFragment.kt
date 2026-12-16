package com.example.facedetectdemo.ui.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.example.facedetectdemo.AppPreferences
import com.example.facedetectdemo.R
import com.example.facedetectdemo.data.FaceRepository
import com.example.facedetectdemo.data.local.MetricsManager
import com.example.facedetectdemo.data.local.RuntimeConfig
import com.example.facedetectdemo.domain.model.FaceResult
import com.example.facedetectdemo.ipc.InferenceClient
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

class CameraFragment : Fragment() {

    private var previewView: PreviewView? = null
    private var overlayView: OverlayView? = null
    private var ivAlignedFace: ImageView? = null

    private lateinit var cameraExecutor: ExecutorService
    private var inferenceExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var ipcSendExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "IpcSendThread")
    }

    private var semaphore = Semaphore(RuntimeConfig.maxInFlight)
    private val requestCounter = AtomicInteger(0)
    private val inFlightMap = ConcurrentHashMap<Int, Long>()

    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SemaphoreWatchdog")
    }

    // 单进程 JNI
    external fun initModel(assetManager: android.content.res.AssetManager): Boolean
    external fun detectFace(data: ByteArray, width: Int, height: Int): FloatArray?
    external fun initLiveness(assetManager: android.content.res.AssetManager): Boolean
    external fun checkLiveness(data: ByteArray, width: Int, height: Int): Float
    external fun initFaceRec(assetManager: android.content.res.AssetManager): Boolean
    external fun extractFeature(data: ByteArray): FloatArray?

    // 双进程
    private var ipcClient: InferenceClient? = null
    private var dualProcessMode = false

    // 双进程发送时的图像尺寸，用于坐标映射
    @Volatile
    private var lastIpcImgW = 0
    @Volatile
    private var lastIpcImgH = 0
    @Volatile
    private var lastIpcSendMs = 0L

    // 最近一帧分析图，用于双进程下右上角对齐图展示
    @Volatile
    private var lastAnalysisBitmap: Bitmap? = null

    // 时序状态
    private var lastRect: RectF? = null
    private var staticStartMs = 0L
    private val liveScoreHistory = ArrayDeque<Float>()

    private val standardLandmarks = floatArrayOf(
        38.2946f, 51.6963f,
        73.5318f, 51.5014f,
        56.0252f, 71.7366f,
        41.5493f, 92.3655f,
        70.7299f, 92.2041f
    )

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            startCamera()
        } else {
            AlertDialog.Builder(requireContext())
                .setTitle("权限被拒绝")
                .setMessage("没有相机权限，无法进行人脸识别。请前往系统设置开启权限。")
                .setPositiveButton("去设置") { _, _ ->
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    intent.data = Uri.parse("package:" + requireContext().packageName)
                    startActivity(intent)
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_camera, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        Log.i(TAG, "onViewCreated dualProcessMode=$dualProcessMode")
        super.onViewCreated(view, savedInstanceState)
        activeInstance = this

        previewView = view.findViewById(R.id.previewView)
        overlayView = view.findViewById(R.id.overlayView)
        ivAlignedFace = view.findViewById(R.id.ivAlignedFace)

        dualProcessMode = isDualProcess()

        cameraExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "CameraThread")
        }

        if (dualProcessMode) {
            initDualProcess()
        } else {
            initSingleProcess()
        }

        startWatchdog()

        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun isDualProcess(): Boolean {
        val dual = AppPreferences.isDualProcessEnabled(requireContext())
        val prefs = requireContext().getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        Log.i(TAG, "isDualProcess=$dual all=${prefs.all}")
        return dual
    }

    private fun initSingleProcess() {
        MetricsManager.updateProcessMode(false)
        dualProcessMode = false
        val detOk = initModel(requireContext().assets)
        val liveOk = initLiveness(requireContext().assets)
        val recOk = initFaceRec(requireContext().assets)
        Log.i(TAG, "单进程模型加载 det=$detOk live=$liveOk rec=$recOk")

        if (!detOk || !liveOk || !recOk) {
            Toast.makeText(context, "AI模型加载失败，请检查 assets", Toast.LENGTH_LONG).show()
            return
        }

        inferenceExecutor = Executors.newFixedThreadPool(RuntimeConfig.inferenceThreads) { r ->
            Thread(r, "InferenceThread-${RuntimeConfig.inferenceThreads}")
        }
        semaphore = Semaphore(RuntimeConfig.maxInFlight)

        MetricsManager.updateThreadConfig(
            RuntimeConfig.inferenceThreads,
            RuntimeConfig.maxInFlight
        )
        MetricsManager.updateSemaphoreState(RuntimeConfig.maxInFlight, 0)
    }

    private fun initDualProcess() {
        dualProcessMode = true
        MetricsManager.updateProcessMode(true)

        ipcClient = InferenceClient(
            context = requireContext(),
            onResult = { result -> handleIpcResult(result) },
            onError = { _, msg ->
                Log.e(TAG, "IPC error: $msg")
                // 每个 tryAcquire 对应一次 onResult / onError，这里释放一次
                semaphore.release()
                MetricsManager.updateSemaphoreState(
                    semaphore.availablePermits(),
                    RuntimeConfig.maxInFlight - semaphore.availablePermits()
                )
            },
            onConnectionChanged = { connected, pid ->
                Log.i(TAG, "IPC connected=$connected inferencePid=$pid")
            }
        )
        activeClient = ipcClient
        ipcClient?.setThreadPoolSize(RuntimeConfig.inferenceThreads)
        ipcClient?.bind()

        MetricsManager.updateThreadConfig(
            RuntimeConfig.inferenceThreads,
            RuntimeConfig.maxInFlight
        )
        MetricsManager.updateSemaphoreState(RuntimeConfig.maxInFlight, 0)
    }

    private fun startWatchdog() {
        watchdogExecutor.scheduleAtFixedRate({
            val now = SystemClock.elapsedRealtime()
            val iterator = inFlightMap.entries.iterator()
            while (iterator.hasNext()) {
                val e = iterator.next()
                if (now - e.value > 3000L) {
                    if (inFlightMap.remove(e.key, e.value)) {
                        semaphore.release()
                        MetricsManager.addTimeoutFrame()
                        MetricsManager.updateSemaphoreState(
                            semaphore.availablePermits(),
                            RuntimeConfig.maxInFlight - semaphore.availablePermits()
                        )
                        Log.e(TAG, "推理任务超时释放信号量 req=${e.key}")
                    }
                }
            }
        }, 500, 500, TimeUnit.MILLISECONDS)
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
                        analyzeFrame(imageProxy)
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
                Log.e(TAG, "相机启动失败", exc)
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    private fun analyzeFrame(imageProxy: ImageProxy) {
        val analyzeStart = SystemClock.elapsedRealtime()

        if (dualProcessMode) {
            val client = ipcClient
            if (client == null || !client.isConnected) {
                imageProxy.close()
                return
            }

            // 双进程不要每帧都发，尽量 80ms 以上一帧，减少排队
            val now = SystemClock.elapsedRealtime()
            if (now - lastIpcSendMs < 80L) {
                imageProxy.close()
                return
            }

            if (!semaphore.tryAcquire()) {
                MetricsManager.addDroppedFrame()
                MetricsManager.updateSemaphoreState(
                    semaphore.availablePermits(),
                    RuntimeConfig.maxInFlight - semaphore.availablePermits()
                )
                imageProxy.close()
                return
            }

            try {
                val finalBitmap = buildFinalBitmap(imageProxy)
                imageProxy.close()

                lastIpcImgW = finalBitmap.width
                lastIpcImgH = finalBitmap.height
                lastIpcSendMs = now
                lastAnalysisBitmap = finalBitmap

                MetricsManager.updateSemaphoreState(
                    semaphore.availablePermits(),
                    RuntimeConfig.maxInFlight - semaphore.availablePermits()
                )

                // 关键：在独立发送线程创建 SharedMemory + Binder 调用，不阻塞相机线程
                ipcSendExecutor.execute {
                    try {
                        client.infer(finalBitmap)
                    } catch (e: Exception) {
                        Log.e(TAG, "ipc infer submit failed", e)
                        semaphore.release()
                        MetricsManager.updateSemaphoreState(
                            semaphore.availablePermits(),
                            RuntimeConfig.maxInFlight - semaphore.availablePermits()
                        )
                    }
                }
            } catch (e: Exception) {
                imageProxy.close()
                semaphore.release()
                Log.e(TAG, "双进程送图失败", e)
            }
            return
        }

        // 单进程
        val now = SystemClock.elapsedRealtime()
        if (!semaphore.tryAcquire()) {
            MetricsManager.addDroppedFrame()
            imageProxy.close()
            return
        }

        val requestId = requestCounter.incrementAndGet()
        inFlightMap[requestId] = now
        MetricsManager.updateSemaphoreState(
            semaphore.availablePermits(),
            RuntimeConfig.maxInFlight - semaphore.availablePermits()
        )

        try {
            val finalBitmap = buildFinalBitmap(imageProxy)
            imageProxy.close()

            val w = finalBitmap.width
            val h = finalBitmap.height
            val byteBuffer = ByteBuffer.allocate(finalBitmap.byteCount)
            finalBitmap.copyPixelsToBuffer(byteBuffer)
            val bytes = byteBuffer.array()

            lastAnalysisBitmap = finalBitmap

            inferenceExecutor.execute {
                try {
                    processSingleTask(requestId, bytes, w, h, finalBitmap)
                } finally {
                    val removed = inFlightMap.remove(requestId)
                    if (removed != null) {
                        semaphore.release()
                    }
                    MetricsManager.updateSemaphoreState(
                        semaphore.availablePermits(),
                        RuntimeConfig.maxInFlight - semaphore.availablePermits()
                    )
                }
            }
        } catch (e: Exception) {
            imageProxy.close()
            if (inFlightMap.remove(requestId) != null) {
                semaphore.release()
            }
            Log.e(TAG, "单进程处理失败", e)
        }
    }

    /**
     * 统一旋转 + 前置镜像。单/双进程都基于这张图，保证坐标一致。
     */
    private fun buildFinalBitmap(imageProxy: ImageProxy): Bitmap {
        val bitmap = imageProxy.toBitmap()
        val matrix = Matrix()
        matrix.postRotate(imageProxy.imageInfo.rotationDegrees.toFloat())
        matrix.postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f)
        return Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            matrix,
            true
        )
    }

    /**
     * 双进程回调
     */
    private fun handleIpcResult(result: InferenceClient.InferenceResultData) {
        try {
            val w = if (lastIpcImgW > 0) lastIpcImgW else 640
            val h = if (lastIpcImgH > 0) lastIpcImgH else 480

            MetricsManager.update(
                result.detectMs,
                result.liveMs,
                result.recMs,
                result.totalMs
            )

            val coords = result.faceCoords
            if (coords.size < 15) {
                requireActivity().runOnUiThread {
                    if (!isAdded || view == null) return@runOnUiThread
                    overlayView?.updateFaces(emptyList())
                    ivAlignedFace?.setImageBitmap(null)
                    resetTemporalState()
                    currentFrameFeature = null
                }
                return
            }

            val rect = RectF(coords[0], coords[1], coords[2], coords[3])
            val score = coords[4]
            val faceCount = result.faceCount

            val landmarks = mutableListOf<PointF>()
            for (i in 0 until 5) {
                val px = coords[5 + i * 2]
                val py = coords[6 + i * 2]
                landmarks.add(mapPointToPreviewView(px, py, w, h))
            }

            val liveProb = result.liveProb.coerceIn(0f, 1f)
            val (avgLive, isStaticPhoto) = updateLiveState(liveProb, coords)

            val isLive = avgLive > LIVENESS_THRESHOLD && !isStaticPhoto

            var identifyName = "未知 (Unknown)"
            var matchScore = 0f
            if (isLive && result.extractedFeature.isNotEmpty()) {
                currentFrameFeature = result.extractedFeature
                var bestName: String? = null
                var bestScore = 0f
                for ((name, saved) in FaceRepository.registeredFaces) {
                    val sim = cosineSimilarity(result.extractedFeature, saved)
                    if (sim > bestScore) {
                        bestScore = sim
                        bestName = name
                    }
                }
                if (bestScore > 0.6f) {
                    identifyName = bestName ?: "未知"
                    matchScore = bestScore
                }
            } else {
                currentFrameFeature = null
            }

            val alignedForDisplay = lastAnalysisBitmap?.let { bmp ->
                try { alignFace(bmp, coords) } catch (_: Exception) { null }
            }

            requireActivity().runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                try {
                    alignedForDisplay?.let { ivAlignedFace?.setImageBitmap(it) }

                    val baseStatus = when {
                        isStaticPhoto -> "检测到静态照片! 风险:高"
                        !isLive -> "攻击(Spoof) 风险:${String.format("%.2f", 1f - avgLive)}"
                        identifyName != "未知 (Unknown)" ->
                            "$identifyName (${String.format("%.2f", matchScore)})"
                        else -> "真人, 未注册"
                    }
                    val statusText = if (faceCount > 1) "$baseStatus [多人脸:取最高分]" else baseStatus

                    val faceResult = FaceResult(
                        bbox = mapRectToPreviewView(rect, w, h),
                        landmarks = landmarks,
                        detectScore = score,
                        livenessScore = avgLive,
                        isLive = isLive,
                        matchName = statusText,
                        matchScore = matchScore
                    )
                    overlayView?.updateFaces(listOf(faceResult))
                } catch (e: Exception) {
                    Log.e(TAG, "双进程 UI 更新异常", e)
                }
            }
        } finally {
            // 双进程每个 tryAcquire 对应一次回调
            semaphore.release()
            MetricsManager.updateSemaphoreState(
                semaphore.availablePermits(),
                RuntimeConfig.maxInFlight - semaphore.availablePermits()
            )
        }
    }

    /**
     * 单进程推理
     */
    private fun processSingleTask(
        requestId: Int,
        bytes: ByteArray,
        w: Int,
        h: Int,
        finalBitmap: Bitmap
    ) {
        val startTime = SystemClock.elapsedRealtime()

        val detStart = SystemClock.elapsedRealtime()
        val resultCoords = detectFace(bytes, w, h)
        val detectMs = SystemClock.elapsedRealtime() - detStart

        if (resultCoords == null || resultCoords.size < 15) {
            requireActivity().runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                overlayView?.updateFaces(emptyList())
                ivAlignedFace?.setImageBitmap(null)
                resetTemporalState()
                currentFrameFeature = null
            }
            return
        }

        // 取最高分人脸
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

        val rect = RectF(coords[0], coords[1], coords[2], coords[3])
        val score = coords[4]

        // 活体
        val liveStart = SystemClock.elapsedRealtime()
        val liveRgb = cropLive80(finalBitmap, coords)
        val liveProb = checkLiveness(liveRgb, 80, 80).coerceIn(0f, 1f)
        val liveMs = SystemClock.elapsedRealtime() - liveStart

        val (avgLive, isStaticPhoto) = updateLiveState(liveProb, coords)
        val isLive = avgLive > LIVENESS_THRESHOLD && !isStaticPhoto

        // 对齐 + 识别
        val alignedFace = alignFace(finalBitmap, coords)
        var identifyName = "未知 (Unknown)"
        var matchScore = 0f
        var recMs = 0L

        if (isLive) {
            val recStart = SystemClock.elapsedRealtime()
            val recRgb = bitmapToRgb(alignedFace)
            val extracted = extractFeature(recRgb)
            recMs = SystemClock.elapsedRealtime() - recStart

            if (extracted != null) {
                currentFrameFeature = extracted
                var bestName: String? = null
                var bestSim = 0f
                for ((name, saved) in FaceRepository.registeredFaces) {
                    val sim = cosineSimilarity(extracted, saved)
                    if (sim > bestSim) {
                        bestSim = sim
                        bestName = name
                    }
                }
                if (bestSim > 0.6f) {
                    identifyName = bestName ?: "未知"
                    matchScore = bestSim
                }
            } else {
                currentFrameFeature = null
            }
        } else {
            currentFrameFeature = null
        }

        val totalMs = SystemClock.elapsedRealtime() - startTime
        MetricsManager.update(detectMs, liveMs, recMs, totalMs)

        val landmarks = mutableListOf<PointF>()
        for (i in 0 until 5) {
            val px = coords[5 + i * 2]
            val py = coords[6 + i * 2]
            landmarks.add(mapPointToPreviewView(px, py, w, h))
        }

        requireActivity().runOnUiThread {
            if (!isAdded || view == null) return@runOnUiThread
            try {
                ivAlignedFace?.setImageBitmap(alignedFace)

                val baseStatus = when {
                    isStaticPhoto -> "检测到静态照片! 风险:高"
                    !isLive -> "攻击(Spoof) 风险:${String.format("%.2f", 1f - avgLive)}"
                    identifyName != "未知 (Unknown)" ->
                        "$identifyName (${String.format("%.2f", matchScore)})"
                    else -> "真人, 未注册"
                }
                val statusText = if (faceCount > 1) "$baseStatus [多人脸:取最高分]" else baseStatus

                val faceResult = FaceResult(
                    bbox = mapRectToPreviewView(rect, w, h),
                    landmarks = landmarks,
                    detectScore = score,
                    livenessScore = avgLive,
                    isLive = isLive,
                    matchName = statusText,
                    matchScore = matchScore
                )
                overlayView?.updateFaces(listOf(faceResult))
            } catch (e: Exception) {
                Log.e(TAG, "单进程 UI 更新异常", e)
            }
        }
    }

    /**
     * 活体平滑 + 静态检测。按时间判断，不受 FPS 影响。
     */
    private fun updateLiveState(liveProb: Float, coords: FloatArray): Pair<Float, Boolean> {
        liveScoreHistory.addLast(liveProb)
        while (liveScoreHistory.size > 5) {
            liveScoreHistory.removeFirst()
        }
        val avgLive = liveScoreHistory.average().toFloat()

        val now = SystemClock.elapsedRealtime()
        val currentRect = RectF(coords[0], coords[1], coords[2], coords[3])

        if (lastRect == null) {
            lastRect = currentRect
            staticStartMs = now
            return avgLive to false
        }

        val dx = abs(currentRect.centerX() - lastRect!!.centerX())
        val dy = abs(currentRect.centerY() - lastRect!!.centerY())
        val widthChange = abs(currentRect.width() - lastRect!!.width())

        if (dx < 10f && dy < 10f && widthChange < 10f) {
            // 保持不动，继续累计时间
            if (staticStartMs == 0L) staticStartMs = now
        } else {
            staticStartMs = now
        }

        lastRect = currentRect
        val isStaticPhoto = staticStartMs > 0L && (now - staticStartMs) > 800L
        return avgLive to isStaticPhoto
    }

    private fun resetTemporalState() {
        lastRect = null
        staticStartMs = 0L
        liveScoreHistory.clear()
    }

    private fun cropLive80(srcBitmap: Bitmap, coords: FloatArray): ByteArray {
        val w0 = srcBitmap.width
        val h0 = srcBitmap.height
        val cx = (coords[0] + coords[2]) / 2f
        val cy = (coords[1] + coords[3]) / 2f
        val boxW = coords[2] - coords[0]
        val boxH = coords[3] - coords[1]
        val newW = boxW * 2.7f
        val newH = boxH * 2.7f

        val left = (cx - newW / 2f).toInt().coerceIn(0, w0 - 1)
        val top = (cy - newH / 2f).toInt().coerceIn(0, h0 - 1)
        val right = (cx + newW / 2f).toInt().coerceIn(left + 1, w0)
        val bottom = (cy + newH / 2f).toInt().coerceIn(top + 1, h0)

        val liveBitmap = Bitmap.createBitmap(srcBitmap, left, top, right - left, bottom - top)
        val scaled = Bitmap.createScaledBitmap(liveBitmap, 80, 80, true)
        return bitmapToRgb(scaled)
    }

    private fun bitmapToRgb(bitmap: Bitmap): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val rgb = ByteArray(w * h * 3)
        var idx = 0
        for (p in pixels) {
            rgb[idx++] = ((p shr 16) and 0xFF).toByte()
            rgb[idx++] = ((p shr 8) and 0xFF).toByte()
            rgb[idx++] = (p and 0xFF).toByte()
        }
        return rgb
    }

    private fun alignFace(srcBitmap: Bitmap, coords: FloatArray): Bitmap {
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

        val matrix = Matrix()
        val ok = try {
            matrix.setPolyToPoly(detected, 0, standardLandmarks, 0, 5)
        } catch (e: Exception) {
            false
        }

        if (!ok) return cropByBoundingBox(srcBitmap, coords)

        val aligned = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(aligned)
        canvas.drawColor(Color.DKGRAY)
        return try {
            canvas.drawBitmap(srcBitmap, matrix, Paint())
            aligned
        } catch (e: Exception) {
            cropByBoundingBox(srcBitmap, coords)
        }
    }

    private fun cropByBoundingBox(srcBitmap: Bitmap, coords: FloatArray): Bitmap {
        try {
            val w0 = srcBitmap.width
            val h0 = srcBitmap.height
            val l = coords[0].coerceIn(0f, w0 - 1f).toInt()
            val t = coords[1].coerceIn(0f, h0 - 1f).toInt()
            val r = coords[2].coerceIn(l + 1f, w0.toFloat()).toInt()
            val b = coords[3].coerceIn(t + 1f, h0.toFloat()).toInt()

            val cropped = Bitmap.createBitmap(srcBitmap, l, t, (r - l).coerceAtLeast(1), (b - t).coerceAtLeast(1))
            return Bitmap.createScaledBitmap(cropped, 112, 112, true)
        } catch (e: Exception) {
            return Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        }
    }

    private fun cosineSimilarity(f1: FloatArray, f2: FloatArray): Float {
        var dot = 0f
        var n1 = 0f
        var n2 = 0f
        val n = minOf(f1.size, f2.size)
        for (i in 0 until n) {
            dot += f1[i] * f2[i]
            n1 += f1[i] * f1[i]
            n2 += f2[i] * f2[i]
        }
        if (n1 == 0f || n2 == 0f) return 0f
        return dot / (sqrt(n1) * sqrt(n2))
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
            rect.left * scale + offsetX,
            rect.top * scale + offsetY,
            rect.right * scale + offsetX,
            rect.bottom * scale + offsetY
        )
    }

    private fun mapPointToPreviewView(
        x: Float,
        y: Float,
        imageWidth: Int,
        imageHeight: Int
    ): PointF {
        val pv = previewView ?: return PointF(x, y)
        val viewWidth = pv.width.toFloat()
        val viewHeight = pv.height.toFloat()
        if (viewWidth == 0f || viewHeight == 0f) return PointF(x, y)

        val scale = max(viewWidth / imageWidth, viewHeight / imageHeight)
        val offsetX = (viewWidth - imageWidth * scale) / 2f
        val offsetY = (viewHeight - imageHeight * scale) / 2f

        return PointF(x * scale + offsetX, y * scale + offsetY)
    }

    fun updateInferenceThreads(n: Int) {
        val size = n.coerceIn(1, 8)
        RuntimeConfig.inferenceThreads = size

        if (dualProcessMode) {
            ipcClient?.setThreadPoolSize(size)
        } else {
            val old = inferenceExecutor
            inferenceExecutor = Executors.newFixedThreadPool(size) { r ->
                Thread(r, "InferenceThread-$size")
            }
            old.shutdown()
        }

        MetricsManager.updateThreadConfig(size, RuntimeConfig.maxInFlight)
    }

    fun updateMaxInFlight(newMax: Int) {
        val target = newMax.coerceIn(1, 8)
        val old = RuntimeConfig.maxInFlight
        if (target == old) return

        RuntimeConfig.maxInFlight = target
        val diff = target - old
        if (diff > 0) {
            semaphore.release(diff)
        } else {
            repeat(-diff) {
                semaphore.tryAcquire()
            }
        }

        MetricsManager.updateThreadConfig(RuntimeConfig.inferenceThreads, target)
        MetricsManager.updateSemaphoreState(
            semaphore.availablePermits(),
            target - semaphore.availablePermits()
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        if (activeInstance === this) activeInstance = null
        if (activeClient === ipcClient) activeClient = null

        try {
            ProcessCameraProvider.getInstance(requireContext()).get().unbindAll()
        } catch (e: Exception) {
            Log.e(TAG, "解绑相机失败", e)
        }

        previewView = null
        overlayView = null
        ivAlignedFace = null
        lastAnalysisBitmap = null

        cameraExecutor.shutdown()
        inferenceExecutor.shutdown()
        ipcSendExecutor.shutdown()
        watchdogExecutor.shutdownNow()
        ipcClient?.unbind()
        ipcClient = null
    }

    fun simulateInferenceCrash() {
        if (!dualProcessMode) {
            Toast.makeText(context, "单进程模式没有独立推理进程", Toast.LENGTH_SHORT).show()
            return
        }
        ipcClient?.crashServiceForTest()
    }

    companion object {
        const val TAG = "CameraFragment"
        const val LIVENESS_THRESHOLD = 0.6f

        init {
            System.loadLibrary("native-lib")
        }

        @Volatile
        var currentFrameFeature: FloatArray? = null

        @Volatile
        var activeInstance: CameraFragment? = null

        @Volatile
        var activeClient: InferenceClient? = null

        fun setInferenceThreads(n: Int) {
            activeInstance?.updateInferenceThreads(n)
        }

        fun setMaxInFlight(n: Int) {
            activeInstance?.updateMaxInFlight(n)
        }
    }
}