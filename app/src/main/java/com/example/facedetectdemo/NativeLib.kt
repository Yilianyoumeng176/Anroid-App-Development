package com.example.facedetectdemo

object NativeLib {
    init { System.loadLibrary("native-lib") }

    // ===== 活体三分类（RealInferenceEngine 用）=====
    external fun loadLiveness(paramPath: String, binPath: String, numThreads: Int): Int
    external fun unloadLiveness()
    external fun runLiveness(bgrData: ByteArray, width: Int, height: Int, outProbs: FloatArray): Int
}