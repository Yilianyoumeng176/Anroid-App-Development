#include <jni.h>
#include <android/log.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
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

// 从 AssetManager 加载 live.param / live.bin
extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_facedetectdemo_ui_camera_CameraFragment_initLiveness(
        JNIEnv* env, jobject,
        jobject assetManager) {
    if (g_loaded) return JNI_TRUE;

    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    if (!mgr) { LOGE("initLiveness: assetManager null"); return JNI_FALSE; }

    g_liveness_net.opt.num_threads        = 2;
    g_liveness_net.opt.use_vulkan_compute = false;

    int r1 = g_liveness_net.load_param(mgr, "live.param");
    int r2 = g_liveness_net.load_model(mgr, "live.bin");
    LOGI("initLiveness: param=%d bin=%d", r1, r2);

    g_loaded = (r1 == 0 && r2 == 0);
    return g_loaded ? JNI_TRUE : JNI_FALSE;
}

// 三分类推理
extern "C" JNIEXPORT jint JNICALL
Java_com_example_facedetectdemo_ui_camera_CameraFragment_checkLiveness3Class(
        JNIEnv* env, jobject,
        jbyteArray bgrData, jint width, jint height,
        jfloatArray outProbs) {
    if (!g_loaded) { LOGE("checkLiveness3Class: model not loaded"); return -1; }
    if (width != INPUT_SIZE || height != INPUT_SIZE) return -2;

    jsize len = env->GetArrayLength(bgrData);
    if (len != width * height * 3) return -3;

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
    if (ret != 0) { LOGE("extract failed %d", ret); return -4; }
    if (out.w < NUM_CLASSES) return -5;

    // 假设类别顺序 [live, print, replay]，如果实测不对，调整这里
    jfloat probs[3] = { out[0], out[1], out[2] };
    env->SetFloatArrayRegion(outProbs, 0, NUM_CLASSES, probs);
    return 0;
}