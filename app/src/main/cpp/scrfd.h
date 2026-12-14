#ifndef FACEDETECTDEMO_SCRFD_H
#define FACEDETECTDEMO_SCRFD_H

#include <net.h>
#include <android/asset_manager.h>

class SCRFD {
public:
    SCRFD();
    ~SCRFD();

    bool load(AAssetManager* mgr, const char* param, const char* bin);

    // 注意这里的参数要改成和 cpp 中一致
    std::vector<float> detect(const unsigned char* rgb_data, int width, int height, float threshold, float nms_threshold);

private:
    ncnn::Net net;
};

#endif //FACEDETECTDEMO_SCRFD_H