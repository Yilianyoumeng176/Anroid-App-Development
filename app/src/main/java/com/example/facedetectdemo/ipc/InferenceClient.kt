package com.example.facedetectdemo.ipc

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SharedMemory
import android.os.SystemClock
import android.util.Log
import com.example.facedetectdemo.data.local.MetricsManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@SuppressLint("NewApi")
class InferenceClient(
    context: Context,
    private val onResult: (InferenceResultData) -> Unit,
    private val onError: (requestId: Int, msg: String) -> Unit,
    private val onConnectionChanged: (connected: Boolean, inferencePid: Int) -> Unit
) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestIdGen = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, PendingRequest>()

    @Volatile
    private var service: IInferenceService? = null

    @Volatile
    private var serviceBinder: IBinder? = null

    @Volatile
    var isConnected = false
        private set

    @Volatile
    var inferencePid = 0
        private set

    @Volatile
    var ipcTotalCount = 0
        private set

    @Volatile
    var ipcTotalLatencyMs = 0L
        private set

    @Volatile
    var e2eTotalLatencyMs = 0L
        private set

    @Volatile
    var reconnectCount = 0
        private set

    private val isBinding = AtomicBoolean(false)
    private val shouldReconnect = AtomicBoolean(true)

    private var deathRecipient: IBinder.DeathRecipient? = null
    private val statsLock = Any()
    private var lastSaveMs = 0L

    private val shmPool = ArrayDeque<SharedMemory>()
    private val shmLock = Any()

    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "IpcWatchdog")
    }

    private data class PendingRequest(
        val startMs: Long,
        val shm: SharedMemory,
        val binderCallMs: Long
    )

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            isBinding.set(false)
            if (binder == null) {
                Log.e(TAG, "onServiceConnected binder is null")
                return
            }

            Log.i(TAG, "onServiceConnected mainPid=${android.os.Process.myPid()}")
            val svc = IInferenceService.Stub.asInterface(binder)
            service = svc
            serviceBinder = binder
            isConnected = true

            val recipient = IBinder.DeathRecipient {
                Log.w(TAG, "inference service died via linkToDeath")
                handleServiceDied("linkToDeath")
            }
            deathRecipient = recipient

            try {
                binder.linkToDeath(recipient, 0)
            } catch (e: Exception) {
                Log.e(TAG, "linkToDeath failed", e)
            }

            inferencePid = try {
                svc.getPid()
            } catch (e: Exception) {
                Log.w(TAG, "getPid failed: ${e.message}")
                0
            }

            MetricsManager.updateServiceState(true, inferencePid, reconnectCount)
            saveStats(true)

            mainHandler.post {
                onConnectionChanged(true, inferencePid)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "onServiceDisconnected")
            handleServiceDied("onServiceDisconnected")
        }
    }

    init {
        watchdog.scheduleAtFixedRate({
            timeoutPendingRequests()
        }, 1000, 500, TimeUnit.MILLISECONDS)
    }

    private fun obtainShm(size: Int): SharedMemory {
        synchronized(shmLock) {
            while (shmPool.isNotEmpty()) {
                val s = shmPool.removeFirst()
                if (s.size >= size) return s
                closeShm(s)
            }
        }
        return SharedMemory.create("frame_${System.nanoTime()}", size)
    }

    private fun recycleShm(shm: SharedMemory) {
        synchronized(shmLock) {
            if (shmPool.size < SHM_POOL_MAX) {
                shmPool.addLast(shm)
            } else {
                closeShm(shm)
            }
        }
    }

    private fun closeShm(shm: SharedMemory) {
        try {
            shm.close()
        } catch (_: Exception) {
        }
    }

    private fun timeoutPendingRequests() {
        val now = SystemClock.elapsedRealtime()
        val timeoutMs = 3000L
        val entries = pending.entries.toList()

        for ((reqId, req) in entries) {
            if (now - req.startMs > timeoutMs) {
                if (pending.remove(reqId, req)) {
                    recycleShm(req.shm)
                    Log.e(TAG, "IPC request timeout req=$reqId after ${now - req.startMs}ms")
                    mainHandler.post {
                        onError(reqId, "IPC request timeout")
                    }
                }
            }
        }
    }

    private fun handleServiceDied(reason: String) {
        val wasConnected = isConnected
        isConnected = false
        service = null
        serviceBinder = null
        inferencePid = 0

        val entries = pending.entries.toList()
        pending.clear()

        for ((reqId, req) in entries) {
            recycleShm(req.shm)
            mainHandler.post {
                onError(reqId, "inference service died: $reason")
            }
        }

        if (wasConnected) {
            reconnectCount++
        }

        MetricsManager.updateServiceState(false, 0, reconnectCount)
        saveStats(false)

        mainHandler.post {
            onConnectionChanged(false, 0)
        }

        if (shouldReconnect.get()) {
            mainHandler.postDelayed({
                if (!isConnected && shouldReconnect.get()) {
                    Log.i(TAG, "attempting reconnect... reason=$reason")
                    bind()
                }
            }, 1000)
        }
    }

    fun bind() {
        if (isConnected) return
        if (!isBinding.compareAndSet(false, true)) {
            Log.d(TAG, "bind already in progress")
            return
        }

        shouldReconnect.set(true)
        val intent = Intent(appContext, InferenceService::class.java)

        try {
            val ok = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            Log.i(TAG, "bindService result=$ok")
            if (!ok) {
                isBinding.set(false)
            }
        } catch (e: Exception) {
            isBinding.set(false)
            Log.e(TAG, "bindService failed", e)
        }
    }

    fun unbind() {
        shouldReconnect.set(false)
        isBinding.set(false)

        val binder = serviceBinder
        val recipient = deathRecipient
        if (binder != null && recipient != null) {
            try {
                binder.unlinkToDeath(recipient, 0)
            } catch (_: Exception) {
            }
        }

        val entries = pending.entries.toList()
        pending.clear()
        for ((reqId, req) in entries) {
            closeShm(req.shm)
            mainHandler.post {
                onError(reqId, "client unbind")
            }
        }

        synchronized(shmLock) {
            shmPool.forEach { closeShm(it) }
            shmPool.clear()
        }

        try {
            appContext.unbindService(connection)
        } catch (e: Exception) {
            Log.e(TAG, "unbind failed", e)
        }

        service = null
        serviceBinder = null
        isConnected = false
        inferencePid = 0

        MetricsManager.updateServiceState(false, 0, reconnectCount)
        saveStats(false)
    }

    fun setThreadPoolSize(size: Int) {
        val svc = service
        if (svc == null || !isConnected) return
        try {
            svc.setThreadPoolSize(size.coerceIn(1, 8))
        } catch (e: Exception) {
            Log.e(TAG, "setThreadPoolSize failed", e)
        }
    }

    fun crashServiceForTest() {
        val svc = service
        if (svc == null || !isConnected) {
            Log.w(TAG, "crashServiceForTest: service not connected")
            return
        }
        try {
            svc.crashForTest()
        } catch (e: Exception) {
            Log.w(TAG, "crashServiceForTest failed: ${e.message}")
        }
    }

    fun setInferDelayMs(delayMs: Int) {
        val svc = service
        if (svc == null || !isConnected) return
        try {
            svc.setInferDelayMs(delayMs.coerceIn(0, 10000))
        } catch (e: Exception) {
            Log.w(TAG, "setInferDelayMs failed: ${e.message}")
        }
    }

    fun getServicePid(): Int {
        val svc = service ?: return 0
        return try {
            svc.getPid()
        } catch (e: Exception) {
            0
        }
    }

    fun infer(bitmap: Bitmap) {
        val svc = service
        if (svc == null || !isConnected) {
            onError(-1, "service not connected")
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            onError(-1, "SharedMemory requires API 27+")
            return
        }

        val requestId = requestIdGen.incrementAndGet()
        var shm: SharedMemory? = null

        try {
            shm = obtainShm(bitmap.byteCount)
            val buffer = shm.mapReadWrite()
            buffer.rewind()
            bitmap.copyPixelsToBuffer(buffer)
            buffer.rewind()

            val finalShm = shm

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
                    val pendingReq = pending.remove(reqId)
                    if (pendingReq == null) {
                        closeShm(finalShm)
                        Log.w(TAG, "ignore stale callback req=$reqId")
                        return
                    }

                    recycleShm(pendingReq.shm)

                    val now = SystemClock.elapsedRealtime()
                    val e2eMs = (now - pendingReq.startMs).coerceAtLeast(0)
                    val binderCallMs = pendingReq.binderCallMs

                    synchronized(statsLock) {
                        ipcTotalCount++
                        ipcTotalLatencyMs += binderCallMs
                        e2eTotalLatencyMs += e2eMs
                    }

                    inferencePid = pid
                    MetricsManager.updateIpcStats(
                        ipcTotalCount,
                        getAvgIpcLatencyMs(),
                        getAvgE2eLatencyMs()
                    )
                    MetricsManager.updateServiceState(true, inferencePid, reconnectCount)

                    saveStatsThrottled(true)

                    mainHandler.post {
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
                                ipcLatencyMs = binderCallMs,
                                e2eLatencyMs = e2eMs,
                                inferencePid = pid
                            )
                        )
                    }
                }

                override fun onError(reqId: Int, message: String?) {
                    val pendingReq = pending.remove(reqId)
                    if (pendingReq != null) {
                        recycleShm(pendingReq.shm)
                    } else {
                        closeShm(finalShm)
                    }

                    mainHandler.post {
                        onError(reqId, message ?: "unknown")
                    }
                }
            }

            val binderStart = SystemClock.elapsedRealtime()
            val placeholder = PendingRequest(
                startMs = binderStart,
                shm = finalShm,
                binderCallMs = 0L
            )
            pending[requestId] = placeholder

            svc.infer(finalShm, bitmap.width, bitmap.height, requestId, cb)

            val binderCallMs = SystemClock.elapsedRealtime() - binderStart
            val old = pending[requestId]
            if (old != null) {
                pending[requestId] = old.copy(binderCallMs = binderCallMs)
            }

        } catch (e: Exception) {
            Log.e(TAG, "infer failed", e)
            val pendingReq = pending.remove(requestId)
            if (pendingReq != null) {
                closeShm(pendingReq.shm)
            } else {
                shm?.let { closeShm(it) }
            }
            mainHandler.post {
                onError(requestId, e.message ?: "infer exception")
            }
        }
    }

    private fun saveStatsThrottled(connected: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (connected && now - lastSaveMs < 1000L) return
        lastSaveMs = now
        saveStats(connected)
    }

    private fun saveStats(connected: Boolean) {
        val avgIpc: Long
        val avgE2e: Long

        synchronized(statsLock) {
            avgIpc = if (ipcTotalCount > 0) ipcTotalLatencyMs / ipcTotalCount else 0L
            avgE2e = if (ipcTotalCount > 0) e2eTotalLatencyMs / ipcTotalCount else 0L
        }

        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CONNECTED, connected)
            .putInt(KEY_PID, inferencePid)
            .putInt(KEY_COUNT, ipcTotalCount)
            .putLong(KEY_AVG_LATENCY, avgIpc)
            .putLong(KEY_AVG_E2E, avgE2e)
            .putInt(KEY_RECONNECT, reconnectCount)
            .apply()
    }

    fun getAvgIpcLatencyMs(): Long {
        synchronized(statsLock) {
            return if (ipcTotalCount > 0) ipcTotalLatencyMs / ipcTotalCount else 0L
        }
    }

    fun getAvgE2eLatencyMs(): Long {
        synchronized(statsLock) {
            return if (ipcTotalCount > 0) e2eTotalLatencyMs / ipcTotalCount else 0L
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
        val e2eLatencyMs: Long = 0,
        val inferencePid: Int = 0
    )

    companion object {
        const val TAG = "InferenceClient"
        private const val SHM_POOL_MAX = 4
        private const val PREFS_NAME = "ipc_stats"
        private const val KEY_CONNECTED = "service_connected"
        private const val KEY_PID = "inference_pid"
        private const val KEY_COUNT = "ipc_count"
        private const val KEY_AVG_LATENCY = "ipc_avg_latency"
        private const val KEY_AVG_E2E = "ipc_avg_e2e"
        private const val KEY_RECONNECT = "ipc_reconnect_count"
    }
}