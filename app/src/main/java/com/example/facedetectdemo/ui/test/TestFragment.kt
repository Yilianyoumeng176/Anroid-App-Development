package com.example.facedetectdemo.ui.test

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.facedetectdemo.R
import com.example.facedetectdemo.data.local.MetricsManager
import com.example.facedetectdemo.data.local.RuntimeConfig
import com.example.facedetectdemo.ui.camera.CameraFragment
import kotlinx.coroutines.launch
import com.example.facedetectdemo.AppPreferences
import android.util.Log

class TestFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_test, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val tvTestSummary = view.findViewById<TextView>(R.id.tvTestSummary)
        val tvIpcState = view.findViewById<TextView>(R.id.tvIpcState)
        val tvRecordState = view.findViewById<TextView>(R.id.tvRecordState)

        // 进程与 IPC
        view.findViewById<Button>(R.id.btnCrashInference).setOnClickListener {
            CameraFragment.activeInstance?.simulateInferenceCrash()
        }
        view.findViewById<Button>(R.id.btnIpcTimeout).setOnClickListener {
            val client = CameraFragment.activeClient
            if (client == null || !client.isConnected) {
                Toast.makeText(context, "请先切到双进程并确保已连接", Toast.LENGTH_SHORT).show()
            } else {
                client.setInferDelayMs(4000)
                Toast.makeText(context, "已设置推理延迟4秒，等待超时", Toast.LENGTH_SHORT).show()
            }
        }
        view.findViewById<Button>(R.id.btnNormalInfer).setOnClickListener {
            CameraFragment.activeClient?.setInferDelayMs(0)
            Toast.makeText(context, "已恢复正常推理", Toast.LENGTH_SHORT).show()
        }
        view.findViewById<Button>(R.id.btnSwitchProcessMode).setOnClickListener {
            val current = AppPreferences.isDualProcessEnabled(requireContext())
            val newVal = !current
            AppPreferences.setDualProcessEnabled(requireContext(), newVal)
            val prefs = requireContext().getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            Log.i("TestFragment", "write dual_process_enabled=$newVal all=${prefs.all}")
            Toast.makeText(
                context,
                "已切换为${if (newVal) "双进程" else "单进程"}，请完全退出并重启 App",
                Toast.LENGTH_LONG
            ).show()
        }

        // 线程
        view.findViewById<Button>(R.id.btnThread1).setOnClickListener {
            CameraFragment.setInferenceThreads(1)
        }
        view.findViewById<Button>(R.id.btnThread2).setOnClickListener {
            CameraFragment.setInferenceThreads(2)
        }
        view.findViewById<Button>(R.id.btnThread4).setOnClickListener {
            CameraFragment.setInferenceThreads(4)
        }

        // 背压
        view.findViewById<Button>(R.id.btnLimit1).setOnClickListener {
            CameraFragment.setMaxInFlight(1)
        }
        view.findViewById<Button>(R.id.btnLimit2).setOnClickListener {
            CameraFragment.setMaxInFlight(2)
        }
        view.findViewById<Button>(R.id.btnLimit4).setOnClickListener {
            CameraFragment.setMaxInFlight(4)
        }

        // 数据采集
        view.findViewById<Button>(R.id.btnStartRecord).setOnClickListener {
            MetricsManager.startRecording()
            Toast.makeText(context, "开始记录性能样本", Toast.LENGTH_SHORT).show()
        }
        view.findViewById<Button>(R.id.btnStopRecord).setOnClickListener {
            MetricsManager.stopRecording()
            Toast.makeText(context, "停止记录，样本数=${MetricsManager.getSampleCount()}", Toast.LENGTH_SHORT).show()
        }
        view.findViewById<Button>(R.id.btnExportCsv).setOnClickListener {
            val file = MetricsManager.exportCsv(requireContext())
            if (file == null) {
                Toast.makeText(context, "没有样本可导出", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "已导出: ${file.absolutePath}", Toast.LENGTH_LONG).show()
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                MetricsManager.metrics.collect { m ->
                    tvTestSummary.text =
                        "线程: ${RuntimeConfig.inferenceThreads} | 背压上限: ${RuntimeConfig.maxInFlight} | " +
                                "FPS: ${String.format("%.1f", m.fps)}"
                    tvIpcState.text =
                        "在途: ${m.inFlightTasks} | 剩余许可: ${m.semaphoreAvailable} | 丢帧: ${m.droppedFrames} | 超时: ${m.timeoutFrames}"
                    tvRecordState.text =
                        "记录状态: ${if (MetricsManager.isRecording()) "记录中" else "已停止"} | 样本数: ${MetricsManager.getSampleCount()}"
                }
            }
        }
    }
}