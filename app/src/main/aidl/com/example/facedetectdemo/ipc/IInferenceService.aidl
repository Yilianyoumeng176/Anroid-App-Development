package com.example.facedetectdemo.ipc;

import android.os.SharedMemory;
import com.example.facedetectdemo.ipc.IInferenceCallback;

interface IInferenceService {
    void infer(in SharedMemory shm, int width, int height, int requestId, IInferenceCallback callback);
    void setThreadPoolSize(int size);
    int getPid();
    void crashForTest();
    void setInferDelayMs(int delayMs);
    void release();
}