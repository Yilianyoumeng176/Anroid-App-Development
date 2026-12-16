#include "liveness.h"
#include <android/asset_manager_jni.h>
#include <math.h>
#include <algorithm>
#include <android/log.h>
#include <cmath> // 引入数学库用于 exp

#define LOG_TAG "FaceNative"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

Liveness::Liveness() {
    net.opt.use_vulkan_compute = false;
    net.opt.num_threads = 2;
}

bool Liveness::load(AAssetManager* mgr, const char* param, const char* bin) {
    if (net.load_param(mgr, param)) return false;
    if (net.load_model(mgr, bin)) return false;
    return true;
}

float Liveness::detect(const unsigned char* rgb_data, int width, int height) {
    ncnn::Mat in = ncnn::Mat::from_pixels(rgb_data, ncnn::Mat::PIXEL_RGB2BGR, width, height);

    const float mean_vals[3] = {0.0f, 0.0f, 0.0f};
    const float norm_vals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
    in.substract_mean_normalize(mean_vals, norm_vals);

    ncnn::Extractor ex = net.create_extractor();
    ex.input("in0", in);

    ncnn::Mat out;
    int ret = ex.extract("out0", out);

    if (ret != 0 || out.empty()) {
        return 0.0f;
    }

    if (out.w >= 3) {
        // 计算 Softmax 概率
        float max_val = std::max({out[0], out[1], out[2]});
        float sum = std::exp(out[0] - max_val) + std::exp(out[1] - max_val) + std::exp(out[2] - max_val);

        float p0 = std::exp(out[0] - max_val) / sum;
        float p1 = std::exp(out[1] - max_val) / sum;
        float p2 = std::exp(out[2] - max_val) / sum;

        LOGD("活体分类: [攻击1:%.2f, 攻击2:%.2f, 真人:%.2f]", p0, p1, p2);

        // 因为你的真脸得分在 out[2] 最高，我们返回 out[2] 的概率
        return p2;
    }

    return 0.0f;
}
