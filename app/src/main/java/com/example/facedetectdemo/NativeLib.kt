// app/src/main/java/com/example/facedetectdemo/NativeLib.kt
package com.example.facedetectdemo

object NativeLib {
    init { System.loadLibrary("native-lib.so") }   // 改成你的 .so 名

    external fun loadLiveness(paramPath: String, binPath: String, numThreads: Int): Int
    external fun unloadLiveness()
    external fun runLiveness(
        bgrData: ByteArray, width: Int, height: Int, outProbs: FloatArray
    ): Int
}