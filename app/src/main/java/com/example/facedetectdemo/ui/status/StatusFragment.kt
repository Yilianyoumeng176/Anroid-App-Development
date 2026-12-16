package com.example.facedetectdemo.ui.status

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.facedetectdemo.AppPreferences
import com.example.facedetectdemo.R
import com.example.facedetectdemo.data.local.MetricsManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class StatusFragment : Fragment() {

    private var tvPid: TextView? = null
    private var tvThreads: TextView? = null
    private var btnToggleDual: Button? = null

    // 缓存最新线程名，供 IPC 轮询刷新时使用
    private var lastCameraThread = "CameraThread"
    private var lastInferenceThread = "InferenceThread"

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_status, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        tvPid = view.findViewById(R.id.tvPid)
        tvThreads = view.findViewById(R.id.tvThreads)
        val tvFps = view.findViewById<TextView>(R.id.tvFps)

        val tvDetect = view.findViewById<TextView>(R.id.tvDetect)
        val pbDetect = view.findViewById<ProgressBar>(R.id.pbDetect)

        val tvLiveness = view.findViewById<TextView>(R.id.tvLiveness)
        val pbLiveness = view.findViewById<ProgressBar>(R.id.pbLiveness)

        val tvRecognize = view.findViewById<TextView>(R.id.tvRecognize)
        val pbRecognize = view.findViewById<ProgressBar>(R.id.pbRecognize)

        val tvTotal = view.findViewById<TextView>(R.id.tvTotal)

        val tvInFlight = view.findViewById<TextView>(R.id.tvInFlight)
        val tvSemaphore = view.findViewById<TextView>(R.id.tvSemaphore)
        val tvDropped = view.findViewById<TextView>(R.id.tvDropped)

        btnToggleDual = view.findViewById(R.id.btnToggleDualProcess)

        // ★ 如果当前文件里已有「推理线程池 / 背压上限」按钮逻辑，保留在这里
        // 例如：view.findViewById<Button>(R.id.xxx).setOnClickListener { ... }

        // 切换单/双进程 + 自动重启
        btnToggleDual?.setOnClickListener {
            val current = AppPreferences.isDualProcessEnabled(requireContext())
            val next = !current
            AppPreferences.setDualProcessEnabled(requireContext(), next)

            Toast.makeText(
                requireContext(),
                "已切换到${if (next) "双进程" else "单进程"}模式，正在自动重启…",
                Toast.LENGTH_SHORT
            ).show()

            viewLifecycleOwner.lifecycleScope.launch {
                delay(350) // 让 Toast 显示出来
                restartApp()
            }
        }

        // 1. 原有 Metrics 订阅
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                MetricsManager.metrics.collect { metrics ->
                    tvInFlight.text = "在途推理任务: ${metrics.inFlightTasks}"
                    tvSemaphore.text = "剩余信号量许可: ${metrics.semaphoreAvailable}"
                    tvDropped.text = "累计丢弃帧数: ${metrics.droppedFrames}"

                    lastCameraThread = metrics.cameraThreadName
                    lastInferenceThread = metrics.inferenceThreadName

                    // ★ 更新 PID / 线程 / 单双进程 / IPC 状态
                    updateProcessAndIpcDisplay(
                        mainPid = metrics.mainPid,
                        cameraThread = lastCameraThread,
                        inferenceThread = lastInferenceThread
                    )

                    tvFps.text = String.format("%.1f", metrics.fps)

                    tvDetect.text = "人脸检测: ${metrics.detectMs} ms"
                    pbDetect.progress = metrics.detectMs.toInt().coerceAtMost(200)

                    tvLiveness.text = "活体检测: ${metrics.livenessMs} ms"
                    pbLiveness.progress = metrics.livenessMs.toInt().coerceAtMost(200)

                    tvRecognize.text = "特征提取: ${metrics.recognizeMs} ms"
                    pbRecognize.progress = metrics.recognizeMs.toInt().coerceAtMost(200)

                    tvTotal.text = "单帧总耗时: ${metrics.totalMs} ms"
                }
            }
        }

        // 2. 定时刷新 IPC / 单双进程状态（即使没有新帧时，掉线/重连也能立刻反映）
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    updateProcessAndIpcDisplay(
                        mainPid = Process.myPid(),
                        cameraThread = lastCameraThread,
                        inferenceThread = lastInferenceThread
                    )
                    delay(500L)
                }
            }
        }
    }

    /**
     * 将单/双进程模式、主/推理 PID、线程、IPC 状态直接显示到原卡片上
     */
    private fun updateProcessAndIpcDisplay(
        mainPid: Int,
        cameraThread: String,
        inferenceThread: String
    ) {
        val ctx = context ?: return
        val dualEnabled = AppPreferences.isDualProcessEnabled(ctx)
        val prefs = ctx.getSharedPreferences("ipc_stats", Context.MODE_PRIVATE)

        // 更新底部按钮文案，一眼看出当前模式
        btnToggleDual?.text = if (dualEnabled) {
            "当前：双进程（点击切单进程并重启）"
        } else {
            "当前：单进程（点击切双进程并重启）"
        }

        if (dualEnabled) {
            val connected = prefs.getBoolean("service_connected", false)
            val inferencePid = prefs.getInt("inference_pid", 0)
            val ipcCount = prefs.getInt("ipc_count", 0)
            val ipcAvgLatency = prefs.getLong("ipc_avg_latency", 0)

            tvPid?.text = buildString {
                append("运行模式: 双进程 (:inference)\n")
                append("主进程 PID: $mainPid\n")
                append("推理进程 PID: ${if (inferencePid > 0) inferencePid else "连接中..."}")
            }

            tvThreads?.text = buildString {
                append("相机线程: $cameraThread\n")
                append("推理线程: InferenceWorker (远程 :inference)\n")
                append("IPC状态: ${if (connected) "已连接" else "未连接/重连中"}\n")
                append("IPC次数: $ipcCount  平均时延: ${ipcAvgLatency}ms")
            }
        } else {
            tvPid?.text = buildString {
                append("运行模式: 单进程 (同进程直连)\n")
                append("进程 PID: $mainPid（推理同进程）")
            }

            tvThreads?.text = buildString {
                append("相机线程: $cameraThread\n")
                append("推理线程: $inferenceThread\n")
                append("IPC状态: 进程内直连（无IPC）")
            }
        }
    }

    /**
     * 自动重启 App：AlarmManager 延迟拉起 + 杀掉当前进程
     */
    private fun restartApp() {
        val ctx = requireContext().applicationContext

        // 1) 先解绑相机，释放相机 HAL 和缓冲
        try {
            val provider = androidx.camera.lifecycle.ProcessCameraProvider
                .getInstance(ctx).get()
            provider.unbindAll()
        } catch (_: Exception) {}

        // 2) 准备拉起 Intent
        val launchIntent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            ?: Intent().setClassName(ctx.packageName, "${ctx.packageName}.MainActivity")

        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        )

        val pendingIntent = PendingIntent.getActivity(
            ctx,
            1001,
            launchIntent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmManager = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        // 延迟 800ms 拉起新进程，给旧相机和旧进程释放时间
        alarmManager.set(
            AlarmManager.RTC,
            System.currentTimeMillis() + 800,
            pendingIntent
        )

        // 200ms 后杀旧进程，留出约 600ms 空档
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            android.os.Process.killProcess(android.os.Process.myPid())
            Runtime.getRuntime().exit(0)
        }, 200)
    }
}