package com.example.facedetectdemo.ui.camera

import androidx.lifecycle.ViewModel
import com.example.facedetectdemo.domain.model.LivenessClass
import com.example.facedetectdemo.domain.model.LivenessSmoothedResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class CameraViewModel : ViewModel() {

    private val _livenessResult = MutableStateFlow<LivenessSmoothedResult?>(null)
    val livenessResult: StateFlow<LivenessSmoothedResult?> = _livenessResult.asStateFlow()

    private val _banner = MutableStateFlow<String?>(null)
    val banner: StateFlow<String?> = _banner.asStateFlow()

    // 当前生效的线程池与背压配置（供状态面板显示，也可写入）
    private val _inferenceThreads = MutableStateFlow(1)
    val inferenceThreads: StateFlow<Int> = _inferenceThreads.asStateFlow()

    private val _maxInFlight = MutableStateFlow(2)
    val maxInFlight: StateFlow<Int> = _maxInFlight.asStateFlow()

    fun postLiveness(result: LivenessSmoothedResult?) {
        _livenessResult.value = result
    }

    fun postBanner(message: String?) {
        _banner.value = message
    }

    fun clearForNoFace() {
        _livenessResult.value = null
        _banner.value = null
    }

    // 供 StatusFragment 调用：更新配置（下次推理循环生效）
    fun setInferenceThreads(n: Int) {
        _inferenceThreads.value = n.coerceIn(1, 4)
    }

    fun setMaxInFlight(n: Int) {
        _maxInFlight.value = n.coerceIn(1, 8)
    }

    fun livenessLabel(): String {
        val r = _livenessResult.value ?: return "活体: --"
        return if (r.isLive) {
            "活体 %.2f (真人)".format(r.liveProb)
        } else {
            val type = when (r.attackType) {
                LivenessClass.PRINT -> "打印"
                LivenessClass.REPLAY -> "屏幕重放"
                else -> "攻击"
            }
            "活体 %.2f | 风险: %s %.2f".format(r.liveProb, type, r.attackRisk)
        }
    }
}