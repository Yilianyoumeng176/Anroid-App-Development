#ifndef FACEDETECTDEMO_LIVENESS_H
#define FACEDETECTDEMO_LIVENESS_H

#include <net.h>

class Liveness {
public:
    Liveness();
    bool load(AAssetManager* mgr, const char* param, const char* bin);

    // 输入 112x112 的对齐人脸（RGB），返回真人概率 (0.0~1.0)
    float detect(const unsigned char* rgb_data, int width, int height);

private:
    ncnn::Net net;
};

#endif