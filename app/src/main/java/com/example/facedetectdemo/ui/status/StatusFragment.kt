package com.example.facedetectdemo.ui.status

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.facedetectdemo.R
import com.example.facedetectdemo.data.local.MetricsManager
import kotlinx.coroutines.launch

class StatusFragment : Fragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.fragment_status, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val tvPid = view.findViewById<TextView>(R.id.tvPid)
        val tvThreads = view.findViewById<TextView>(R.id.tvThreads)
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

        val tvTimeout = view.findViewById<TextView>(R.id.tvTimeout)
        val btnThread1 = view.findViewById<android.widget.Button>(R.id.btnThread1)
        val btnThread2 = view.findViewById<android.widget.Button>(R.id.btnThread2)
        val btnThread4 = view.findViewById<android.widget.Button>(R.id.btnThread4)
        val btnLimit1 = view.findViewById<android.widget.Button>(R.id.btnLimit1)
        val btnLimit2 = view.findViewById<android.widget.Button>(R.id.btnLimit2)
        val btnLimit4 = view.findViewById<android.widget.Button>(R.id.btnLimit4)

        btnThread1.setOnClickListener { com.example.facedetectdemo.ui.camera.CameraFragment.setInferenceThreads(1) }
        btnThread2.setOnClickListener { com.example.facedetectdemo.ui.camera.CameraFragment.setInferenceThreads(2) }
        btnThread4.setOnClickListener { com.example.facedetectdemo.ui.camera.CameraFragment.setInferenceThreads(4) }

        btnLimit1.setOnClickListener { com.example.facedetectdemo.ui.camera.CameraFragment.setMaxInFlight(1) }
        btnLimit2.setOnClickListener { com.example.facedetectdemo.ui.camera.CameraFragment.setMaxInFlight(2) }
        btnLimit4.setOnClickListener { com.example.facedetectdemo.ui.camera.CameraFragment.setMaxInFlight(4) }


        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                MetricsManager.metrics.collect { metrics ->
                    tvInFlight.text = "在途推理任务: ${metrics.inFlightTasks}"
                    tvSemaphore.text = "剩余信号量许可: ${metrics.semaphoreAvailable}"
                    tvDropped.text = "累计丢弃帧数: ${metrics.droppedFrames}"

                    // 基础信息
                    tvPid.text = "进程 PID: ${metrics.mainPid}"
                    tvThreads.text = "相机线程: ${metrics.cameraThreadName}\n推理线程: ${metrics.inferenceThreadName}"
                    tvFps.text = String.format("%.1f", metrics.fps)

                    tvTimeout.text = "信号量超时释放次数: ${metrics.timeoutFrames}"
                    tvThreads.text = "相机线程: ${metrics.cameraThreadName}\n推理线程池: ${metrics.inferenceThreadName} (规模 ${metrics.inferenceThreads})"

                    // 耗时数据与进度条同步 (max 设为 200ms，超过 200ms 会填满)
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
    }
}