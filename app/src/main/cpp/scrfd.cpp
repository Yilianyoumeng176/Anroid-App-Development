#include "scrfd.h"
#include <android/asset_manager_jni.h>
#include <math.h>
#include <android/log.h>
#include <algorithm>
#include <vector>

#define LOG_TAG "FaceNative"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

static inline float intersection_area(const float* a, const float* b) {
    float x1 = std::max(a[0], b[0]);
    float y1 = std::max(a[1], b[1]);
    float x2 = std::min(a[2], b[2]);
    float y2 = std::min(a[3], b[3]);
    float w = std::max(0.f, x2 - x1);
    float h = std::max(0.f, y2 - y1);
    return w * h;
}

static void nms_sorted_bboxes(const std::vector<float>& bboxes, std::vector<int>& picked, float nms_threshold, int num_points) {
    picked.clear();
    int stride = 5 + num_points * 2;
    const int n = bboxes.size() / stride;
    std::vector<float> areas(n);
    for (int i = 0; i < n; i++) {
        float x1 = bboxes[i * stride];
        float y1 = bboxes[i * stride + 1];
        float x2 = bboxes[i * stride + 2];
        float y2 = bboxes[i * stride + 3];
        areas[i] = (x2 - x1) * (y2 - y1);
    }

    for (int i = 0; i < n; i++) {
        const float* a = &bboxes[i * stride];
        int keep = 1;
        for (int j = 0; j < (int)picked.size(); j++) {
            const float* b = &bboxes[picked[j] * stride];
            float inter_area = intersection_area(a, b);
            float union_area = areas[i] + areas[picked[j]] - inter_area;
            if (inter_area / union_area > nms_threshold) keep = 0;
        }
        if (keep) picked.push_back(i);
    }
}

SCRFD::SCRFD() {
    net.opt.use_vulkan_compute = false;
    net.opt.num_threads = 4;
}

SCRFD::~SCRFD() {}

bool SCRFD::load(AAssetManager* mgr, const char* param, const char* bin) {
    if (net.load_param(mgr, param)) return false;
    if (net.load_model(mgr, bin)) return false;
    return true;
}

std::vector<float> SCRFD::detect(const unsigned char* rgb_data, int width, int height, float threshold, float nms_threshold) {
    std::vector<float> faces;
    std::vector<float> bboxes;

    float target_size = 640.0f;
    float scale = std::min(target_size / width, target_size / height);
    int new_w = width * scale;
    int new_h = height * scale;

    ncnn::Mat in = ncnn::Mat::from_pixels_resize(rgb_data, ncnn::Mat::PIXEL_RGBA2BGR, width, height, new_w, new_h);

    int wpad = 640 - new_w;
    int hpad = 640 - new_h;
    ncnn::Mat in_pad;
    ncnn::copy_make_border(in, in_pad, hpad / 2, hpad - hpad / 2, wpad / 2, wpad - wpad / 2, ncnn::BORDER_CONSTANT, 0.f);

    const float mean_vals[3] = {127.5f, 127.5f, 127.5f};
    const float norm_vals[3] = {1.0f / 128.0f, 1.0f / 128.0f, 1.0f / 128.0f};
    in_pad.substract_mean_normalize(mean_vals, norm_vals);

    ncnn::Extractor ex = net.create_extractor();

    // 2.5G 输入名是 "in0"
    ex.input("in0", in_pad);

    int strides[3] = {8, 16, 32};
    const char* score_names[3] = {"out0", "out1", "out2"};
    const char* bbox_names[3] = {"out3", "out4", "out5"};
    const char* kps_names[3] = {"out6", "out7", "out8"};

    for (int s = 0; s < 3; s++) {
        ncnn::Mat score_blob, bbox_blob, kps_blob;
        ex.extract(score_names[s], score_blob);
        ex.extract(bbox_names[s], bbox_blob);
        ex.extract(kps_names[s], kps_blob);

        if (score_blob.empty() || bbox_blob.empty() || kps_blob.empty()) {
            LOGD("第 %d 层输出为空!", s);
            continue;
        }

        // 打印出真实的维度，供我们排查
        if (s == 0) {
            LOGD("维度状态: score(%d,%d) bbox(%d,%d) kps(%d,%d)",
                 score_blob.w, score_blob.h, bbox_blob.w, bbox_blob.h, kps_blob.w, kps_blob.h);
        }

        int feat_stride = strides[s];
        int num_anchors = score_blob.w * score_blob.h; // 安全计算总数
        int grid_w = 640 / feat_stride;

        for (int i = 0; i < num_anchors; i++) {
            float score = score_blob[i]; // 一维读取
            if (score >= threshold) {
                int x = (i / 2) % grid_w;
                int y = (i / 2) / grid_w;

                float cx = (x + 0.5f) * feat_stride;
                float cy = (y + 0.5f) * feat_stride;

                // 安全读取：直接基于内存偏移，防止 row() 越界
                const float* bbox_ptr = (const float*)bbox_blob.data;
                float dl = bbox_ptr[i * 4 + 0] * feat_stride;
                float dt = bbox_ptr[i * 4 + 1] * feat_stride;
                float dr = bbox_ptr[i * 4 + 2] * feat_stride;
                float db = bbox_ptr[i * 4 + 3] * feat_stride;

                float x1 = (cx - dl - wpad / 2.0f) / scale;
                float y1 = (cy - dt - hpad / 2.0f) / scale;
                float x2 = (cx + dr - wpad / 2.0f) / scale;
                float y2 = (cy + db - hpad / 2.0f) / scale;

                bboxes.push_back(x1);
                bboxes.push_back(y1);
                bboxes.push_back(x2);
                bboxes.push_back(y2);
                bboxes.push_back(score);

                // 安全读取关键点
                const float* kps_ptr = (const float*)kps_blob.data;
                for (int k = 0; k < 5; k++) {
                    float kps_x = (cx + kps_ptr[i * 10 + k * 2] * feat_stride - wpad / 2.0f) / scale;
                    float kps_y = (cy + kps_ptr[i * 10 + k * 2 + 1] * feat_stride - hpad / 2.0f) / scale;
                    bboxes.push_back(kps_x);
                    bboxes.push_back(kps_y);
                }
            }
        }
    }

    std::vector<int> picked;
    nms_sorted_bboxes(bboxes, picked, nms_threshold, 5);

    for (int i = 0; i < picked.size(); i++) {
        int idx = picked[i];
        int stride_len = 15;
        for (int k = 0; k < stride_len; k++) {
            faces.push_back(bboxes[idx * stride_len + k]);
        }
    }

    return faces;
}