package com.example.facedetectdemo.ipc

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import android.os.SharedMemory
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

@SuppressLint("NewApi")
class InferenceClient(
    private val context: Context,
    private val onResult: (InferenceResultData) -> Unit,
    private val onError: (requestId: Int, msg: String) -> Unit,
    private val onConnectionChanged: (connected: Boolean, inferencePid: Int) -> Unit
) {

    private var service: IInferenceService? = null
    private val requestIdGen = AtomicInteger(0)
    private val pendingStartMs = mutableMapOf<Int, Long>()

    @Volatile var ipcTotalCount = 0
    @Volatile var ipcTotalLatencyMs = 0L
    @Volatile var inferencePid = 0
    @Volatile var isConnected = false

    private fun saveStats(connected: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CONNECTED, connected)
            .putInt(KEY_PID, inferencePid)
            .putInt(KEY_COUNT, ipcTotalCount)
            .putLong(KEY_AVG_LATENCY, if (ipcTotalCount > 0) ipcTotalLatencyMs / ipcTotalCount else 0L)
            .apply()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            Log.i(TAG, "onServiceConnected")
            val svc = IInferenceService.Stub.asInterface(binder)
            service = svc
            isConnected = true
            saveStats(true)
            onConnectionChanged(true, inferencePid)

            try {
                binder?.linkToDeath({
                    Log.w(TAG, "inference service died")
                    handleServiceDied()
                }, 0)
            } catch (e: Exception) {
                Log.e(TAG, "linkToDeath failed", e)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "onServiceDisconnected")
            handleServiceDied()
        }
    }

    private fun handleServiceDied() {
        service = null
        isConnected = false
        inferencePid = 0
        saveStats(false)
        onConnectionChanged(false, 0)
        android.os.Handler(context.mainLooper).postDelayed({
            if (!isConnected) {
                Log.i(TAG, "attempting reconnect...")
                bind()
            }
        }, 1000)
    }

    fun bind() {
        if (isConnected) return
        val intent = Intent(context, InferenceService::class.java)
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    fun unbind() {
        if (isConnected) {
            try {
                context.unbindService(connection)
            } catch (e: Exception) {
                Log.e(TAG, "unbind failed", e)
            }
        }
        isConnected = false
        service = null
        saveStats(false)
    }

    fun infer(bitmap: Bitmap) {
        val svc = service
        if (svc == null) {
            onError(-1, "service not connected")
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            onError(-1, "SharedMemory requires API 27+")
            return
        }

        val requestId = requestIdGen.incrementAndGet()
        pendingStartMs[requestId] = System.currentTimeMillis()

        try {
            // 创建 SharedMemory（Parcelable 跨进程传）
            val shm = SharedMemory.create("frame_$requestId", bitmap.byteCount)
            val buffer = shm.mapReadWrite()
            bitmap.copyPixelsToBuffer(buffer)
            buffer.rewind()

            val cb = object : IInferenceCallback.Stub() {
                override fun onResult(
                    reqId: Int,
                    faceCoords: FloatArray?,
                    faceCount: Int,
                    liveProb: Float,
                    printProb: Float,
                    replayProb: Float,
                    extractedFeature: FloatArray?,
                    detectMs: Long,
                    liveMs: Long,
                    recMs: Long,
                    totalMs: Long,
                    pid: Int
                ) {
                    // 回调到达时关闭主进程 shm（Binder 已 dup，服务端有独立 fd）
                    try { shm.close() } catch (_: Exception) {}

                    val startMs = pendingStartMs.remove(reqId) ?: System.currentTimeMillis()
                    val ipcLatency = System.currentTimeMillis() - startMs
                    ipcTotalCount++
                    ipcTotalLatencyMs += ipcLatency
                    inferencePid = pid
                    saveStats(true)

                    onResult(
                        InferenceResultData(
                            faceCoords = faceCoords ?: FloatArray(0),
                            faceCount = faceCount,
                            liveProb = liveProb,
                            printProb = printProb,
                            replayProb = replayProb,
                            extractedFeature = extractedFeature ?: FloatArray(0),
                            detectMs = detectMs,
                            liveMs = liveMs,
                            recMs = recMs,
                            totalMs = totalMs,
                            ipcLatencyMs = ipcLatency,
                            inferencePid = pid
                        )
                    )
                }

                override fun onError(reqId: Int, message: String?) {
                    try { shm.close() } catch (_: Exception) {}
                    pendingStartMs.remove(reqId)
                    onError(reqId, message ?: "unknown")
                }
            }

            // 直接传 SharedMemory 对象（Binder 会自动 dup fd）
            svc.infer(shm, bitmap.width, bitmap.height, requestId, cb)
        } catch (e: Exception) {
            Log.e(TAG, "infer failed", e)
            pendingStartMs.remove(requestId)
            onError(requestId, e.message ?: "infer exception")
        }
    }

    data class InferenceResultData(
        val faceCoords: FloatArray,
        val faceCount: Int,
        val liveProb: Float,
        val printProb: Float,
        val replayProb: Float,
        val extractedFeature: FloatArray,
        val detectMs: Long,
        val liveMs: Long,
        val recMs: Long,
        val totalMs: Long,
        val ipcLatencyMs: Long = 0,
        val inferencePid: Int = 0
    )

    companion object {
        const val TAG = "InferenceClient"
        private const val PREFS_NAME = "ipc_stats"
        private const val KEY_CONNECTED = "service_connected"
        private const val KEY_PID = "inference_pid"
        private const val KEY_COUNT = "ipc_count"
        private const val KEY_AVG_LATENCY = "ipc_avg_latency"
    }
}