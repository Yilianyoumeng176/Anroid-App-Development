#include "facerec.h"
#include <android/log.h>
#include <cmath>

#define LOG_TAG "FaceNative"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

FaceRec::FaceRec() {
    net.opt.use_vulkan_compute = false;
    net.opt.num_threads = 2;
}

bool FaceRec::load(AAssetManager* mgr, const char* param, const char* bin) {
    if (net.load_param(mgr, param)) return false;
    if (net.load_model(mgr, bin)) return false;
    return true;
}

std::vector<float> FaceRec::extract(const unsigned char* rgb_data) {
    // 112x112 输入
    ncnn::Mat in = ncnn::Mat::from_pixels(rgb_data, ncnn::Mat::PIXEL_RGB, 112, 112);

    // 归一化到 [-1, 1]
    const float mean_vals[3] = {127.5f, 127.5f, 127.5f};
    const float norm_vals[3] = {1.0f / 128.0f, 1.0f / 128.0f, 1.0f / 128.0f};
    in.substract_mean_normalize(mean_vals, norm_vals);

    ncnn::Extractor ex = net.create_extractor();

    // 自动尝试输入层名字
    int ret_in = ex.input("input", in);
    if (ret_in != 0) ret_in = ex.input("data", in);
    if (ret_in != 0) ret_in = ex.input("in0", in);

    if (ret_in != 0) {
        LOGD("输入层名字错误！请打开 face.param 查看第一行");
        return std::vector<float>();
    }

    ncnn::Mat out;
    // 自动尝试常见的输出层名字
    int ret = ex.extract("output", out);
    if (ret != 0) ret = ex.extract("fc1", out);
    if (ret != 0) ret = ex.extract("out0", out);
    if (ret != 0) ret = ex.extract("prob", out);

    if (ret != 0) {
        LOGD("提取特征彻底失败! 请用记事本打开 face.param，看看最后一层叫什么名字！");
        return std::vector<float>();
    }

    std::vector<float> feature;
    if (ret == 0 && !out.empty()) {
        // 将输出展平
        int dims = out.w * out.h * out.c;
        feature.resize(dims);
        for (int i = 0; i < dims; i++) {
            feature[i] = out[i];
        }

        // L2 归一化
        float sum = 0.0f;
        for (float val : feature) sum += val * val;
        float norm = std::sqrt(sum);
        if (norm > 0) {
            for (float& val : feature) val /= norm;
        }
        LOGD("特征提取成功，维度: %d", dims);
    } else {
        LOGD("特征提取彻底失败! 请检查模型");
    }

    return feature;
}