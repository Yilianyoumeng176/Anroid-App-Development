package com.example.facedetectdemo.ui.camera

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.facedetectdemo.data.mock.MockInferenceEngine
import com.example.facedetectdemo.domain.engine.InferenceEngine
import com.example.facedetectdemo.domain.model.InferenceResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class CameraViewModel : ViewModel() {

    // 这里先注入 Mock 引擎，以后换成 RealInferenceEngine
    private val engine: InferenceEngine = MockInferenceEngine()

    // 使用 StateFlow 将结果通知给 UI
    private val _inferenceResult = MutableStateFlow<InferenceResult?>(null)
    val inferenceResult: StateFlow<InferenceResult?> = _inferenceResult

    fun processFrame(data: ByteArray, width: Int, height: Int) {
        viewModelScope.launch {
            // 调用接口进行推理
            val result = engine.infer(data, width, height)
            _inferenceResult.value = result
        }
    }
}