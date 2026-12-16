#include <jni.h>
#include <android/asset_manager_jni.h>
#include <string>
#include "scrfd.h"
#include "liveness.h"
#include "facerec.h"

SCRFD* scrfd = nullptr;
Liveness* liveness = nullptr;
FaceRec* faceRec = nullptr;

// ===== 检测模型 =====
extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_facedetectdemo_ui_camera_CameraFragment_initModel(
        JNIEnv* env, jobject, jobject assetManager) {
    if (scrfd == nullptr) scrfd = new SCRFD();
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    return scrfd->load(mgr, "det.param", "det.bin");
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_facedetectdemo_ui_camera_CameraFragment_detectFace(
        JNIEnv* env, jobject, jbyteArray imageData, jint width, jint height) {
    if (scrfd == nullptr) return nullptr;
    jbyte* bufferPtr = env->GetByteArrayElements(imageData, nullptr);
    std::vector<float> result = scrfd->detect((unsigned char*)bufferPtr, width, height, 0.5f, 0.45f);
    env->ReleaseByteArrayElements(imageData, bufferPtr, JNI_ABORT);

    if (result.empty()) return nullptr;
    jfloatArray outArray = env->NewFloatArray(result.size());
    env->SetFloatArrayRegion(outArray, 0, result.size(), result.data());
    return outArray;
}

// ===== 活体模型 =====
extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_facedetectdemo_ui_camera_CameraFragment_initLiveness(
        JNIEnv* env, jobject, jobject assetManager) {
    if (liveness == nullptr) liveness = new Liveness();
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    return liveness->load(mgr, "live.param", "live.bin");
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_example_facedetectdemo_ui_camera_CameraFragment_checkLiveness(
        JNIEnv* env, jobject, jbyteArray imageData, jint width, jint height) {
    if (liveness == nullptr) return 0.0f;
    jbyte* bufferPtr = env->GetByteArrayElements(imageData, nullptr);
    float score = liveness->detect((unsigned char*)bufferPtr, width, height);
    env->ReleaseByteArrayElements(imageData, bufferPtr, JNI_ABORT);
    return score;
}

// ===== 识别模型 =====
extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_facedetectdemo_ui_camera_CameraFragment_initFaceRec(
        JNIEnv* env, jobject, jobject assetManager) {
    if (faceRec == nullptr) faceRec = new FaceRec();
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    return faceRec->load(mgr, "face.param", "face.bin");
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_facedetectdemo_ui_camera_CameraFragment_extractFeature(
        JNIEnv* env, jobject, jbyteArray imageData) {
    if (faceRec == nullptr) return nullptr;
    jbyte* bufferPtr = env->GetByteArrayElements(imageData, nullptr);
    std::vector<float> feature = faceRec->extract((unsigned char*)bufferPtr);
    env->ReleaseByteArrayElements(imageData, bufferPtr, JNI_ABORT);

    if (feature.empty()) return nullptr;
    jfloatArray outArray = env->NewFloatArray(feature.size());
    env->SetFloatArrayRegion(outArray, 0, feature.size(), feature.data());
    return outArray;
}