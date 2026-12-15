#include <jni.h>
#include <android/log.h>
#include <net.h>

#define LOG_TAG "LivenessJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
    ncnn::Net g_liveness_net;
    bool g_loaded = false;
    constexpr int INPUT_SIZE = 80;
    constexpr int NUM_CLASSES = 3;
}

// 从文件路径加载（由 Kotlin 侧把 assets 拷到 filesDir 后传入路径）
extern "C" JNIEXPORT jint JNICALL
Java_com_example_facedetectdemo_NativeLib_loadLiveness(
        JNIEnv* env, jclass,
        jstring paramPath, jstring binPath, jint numThreads) {
    const char* param = env->GetStringUTFChars(paramPath, nullptr);
    const char* bin   = env->GetStringUTFChars(binPath,   nullptr);

    g_liveness_net.opt.num_threads        = (numThreads > 0) ? numThreads : 2;
    g_liveness_net.opt.use_vulkan_compute = false;
    g_liveness_net.opt.use_fp16_packed    = false;
    g_liveness_net.opt.use_fp16_storage   = false;
    g_liveness_net.opt.use_fp16_arithmetic= false;

    int r1 = g_liveness_net.load_param(param);
    int r2 = g_liveness_net.load_model(bin);

    env->ReleaseStringUTFChars(paramPath, param);
    env->ReleaseStringUTFChars(binPath,   bin);

    g_loaded = (r1 == 0 && r2 == 0);
    LOGI("loadLiveness: param=%d bin=%d loaded=%d", r1, r2, g_loaded);
    return g_loaded ? 0 : -1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_facedetectdemo_NativeLib_unloadLiveness(JNIEnv*, jclass) {
    g_liveness_net.clear();
    g_loaded = false;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_facedetectdemo_NativeLib_runLiveness(
        JNIEnv* env, jclass,
        jbyteArray bgrData, jint width, jint height,
        jfloatArray outProbs) {
    if (!g_loaded) { LOGE("runLiveness: model not loaded"); return -1; }
    if (width != INPUT_SIZE || height != INPUT_SIZE) {
        LOGE("runLiveness: expected %dx%d, got %dx%d", INPUT_SIZE, INPUT_SIZE, width, height);
        return -2;
    }
    jsize len = env->GetArrayLength(bgrData);
    if (len != width * height * 3) {
        LOGE("runLiveness: len %d != %d", len, width * height * 3);
        return -3;
    }

    jbyte* ptr = env->GetByteArrayElements(bgrData, nullptr);

    ncnn::Mat in(width, height, 3);
    float* chB = in.channel(0);
    float* chG = in.channel(1);
    float* chR = in.channel(2);

    for (int i = 0; i < height; ++i) {
        for (int j = 0; j < width; ++j) {
            int src = (i * width + j) * 3;
            int dst = i * width + j;
            chB[dst] = (static_cast<float>(ptr[src + 0]) - 127.5f) / 127.5f;
            chG[dst] = (static_cast<float>(ptr[src + 1]) - 127.5f) / 127.5f;
            chR[dst] = (static_cast<float>(ptr[src + 2]) - 127.5f) / 127.5f;
        }
    }
    env->ReleaseByteArrayElements(bgrData, ptr, JNI_ABORT);

    ncnn::Extractor ex = g_liveness_net.create_extractor();
    ex.input("input", in);
    ncnn::Mat out;
    int ret = ex.extract("prob", out);
    // 在 jint ret = ex.extract("prob", out); 之后加
    LOGI("runLiveness raw probs: [0]=%.4f [1]=%.4f [2]=%.4f",
         out[0], out[1], out[2]);
    if (ret != 0) { LOGE("runLiveness: extract failed %d", ret); return -4; }
    if (out.w < NUM_CLASSES) {
        LOGE("runLiveness: output w=%d < 3", out.w);
        return -5;
    }

    // 类别顺序 [live, print, replay]；如果实测不对改这里
    jfloat probs[3] = { out[0], out[1], out[2] };
    env->SetFloatArrayRegion(outProbs, 0, NUM_CLASSES, probs);
    return 0;
}