// IInferenceCallback.aidl
package com.example.facedetectdemo.ipc;

interface IInferenceCallback {
    /**
     * @param requestId        请求编号
     * @param faceCoords       15 个值：x1,y1,x2,y2,score,lmk1x,lmk1y,...,lmk5x,lmk5y
     *                         空数组 = 无人脸
     * @param faceCount        人脸总数（主进程用于多脸提示）
     * @param liveProb         活体概率（0-1）
     * @param printProb        打印攻击概率
     * @param replayProb       屏幕重放概率
     * @param extractedFeature 512 维特征向量（仅在活体通过时非空，否则空数组）
     * @param detectMs         检测耗时
     * @param liveMs           活体耗时
     * @param recMs            识别耗时
     * @param totalMs          总耗时
     * @param inferencePid     推理进程 PID（用于状态面板展示）
     */
    void onResult(int requestId,
                  in float[] faceCoords,
                  int faceCount,
                  float liveProb,
                  float printProb,
                  float replayProb,
                  in float[] extractedFeature,
                  long detectMs,
                  long liveMs,
                  long recMs,
                  long totalMs,
                  int inferencePid);

    void onError(int requestId, String message);
}