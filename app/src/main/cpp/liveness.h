#ifndef FACEDETECTDEMO_LIVENESS_H
#define FACEDETECTDEMO_LIVENESS_H

#include <net.h>
#include <vector>
#include <android/asset_manager.h>

class Liveness {
public:
    Liveness();
    bool load(AAssetManager* mgr, const char* param, const char* bin);

    // 返回 [真人概率, 纸质打印概率, 屏幕重放概率]
    std::vector<float> detect(const unsigned char* rgb_data, int width, int height);

private:
    ncnn::Net net;
};

#endif