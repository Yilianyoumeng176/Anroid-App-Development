#ifndef FACEDETECTDEMO_FACEREC_H
#define FACEDETECTDEMO_FACEREC_H

#include <net.h>
#include <vector>

class FaceRec {
public:
    FaceRec();
    bool load(AAssetManager* mgr, const char* param, const char* bin);
    // 输入 112x112 的 RGB 图像，输出 128 维特征向量
    std::vector<float> extract(const unsigned char* rgb_data);

private:
    ncnn::Net net;
};

#endif