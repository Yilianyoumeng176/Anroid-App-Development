#include "liveness.h"
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <cmath>
#include <algorithm>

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

std::vector<float> Liveness::detect(const unsigned char* rgb_data, int width, int height) {
    // 先恢复之前能让真人 out[2] 变高的预处理：
    // RGB + 0~1 归一化
    ncnn::Mat in = ncnn::Mat::from_pixels(rgb_data, ncnn::Mat::PIXEL_RGB, width, height);

    const float mean_vals[3] = {0.0f, 0.0f, 0.0f};
    const float norm_vals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
    in.substract_mean_normalize(mean_vals, norm_vals);

    ncnn::Extractor ex = net.create_extractor();
    if (ex.input("in0", in) != 0) {
        LOGD("活体输入层错误");
        return std::vector<float>(3, 0.0f);
    }

    ncnn::Mat out;
    int ret = ex.extract("out0", out);
    if (ret != 0 || out.empty()) {
        LOGD("活体提取失败 ret=%d", ret);
        return std::vector<float>(3, 0.0f);
    }

    std::vector<float> result(3, 0.0f);

    if (out.w >= 3) {
        float max_val = std::max({out[0], out[1], out[2]});
        float e0 = std::exp(out[0] - max_val);
        float e1 = std::exp(out[1] - max_val);
        float e2 = std::exp(out[2] - max_val);
        float sum = e0 + e1 + e2;

        float p0 = e0 / sum;
        float p1 = e1 / sum;
        float p2 = e2 / sum;

        LOGD("活体原始三类: out0=%.3f, out1=%.3f, out2=%.3f", p0, p1, p2);

        // 你之前实测 out2 是真人
        result[0] = p2; // 真人
        result[1] = p0; // 打印攻击（若反了，与 result[2] 对调）
        result[2] = p1; // 屏幕重放（若反了，与 result[1] 对调）

        LOGD("映射后: 真人=%.3f, 打印=%.3f, 重放=%.3f",
             result[0], result[1], result[2]);
    }

    return result;
}