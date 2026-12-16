# 智眸人脸：Android 离线轻量化 AI 人脸检测、识别与活体检测

《操作系统》综合实验项目。在 Android 真机上离线部署 SCRFD-500M-KPS（检测）、MiniFASNetV2（活体）、EdgeFace-XXS / MobileFaceNet（识别），并结合双进程 Binder IPC、SharedMemory、线程池调度、Semaphore 背压、超时/崩溃恢复等 OS 机制。

## 主要功能
- 前置摄像头实时预览：检测框、5 关键点、置信度、三阶段延迟、有效 FPS
- 本地人脸注册、改名、删除、余弦相似度匹配、未知拒识（默认阈值 0.6）
- 活体检测：2.7x 裁剪 80×80、多帧滑动平均、静态照片时间判据；活体不过跳过识别
- 单/双进程可切换；推理线程池 1/2/4 可配；Semaphore 背压上限 1/2/4 可配
- 状态页：PID、线程名、IPC 状态/次数/平均时延、在途任务、剩余许可、丢帧/超时、三模型耗时
- 模拟测试页：模拟推理崩溃、IPC 超时、恢复、开始/停止记录、导出 CSV

## 系统架构与 OS 机制
- **双进程（默认）**：主进程负责 UI/Camera/Semaphore/指标；`:inference` 进程负责三模型推理，AIDL 跨进程调用。
- **SharedMemory**：跨进程传图，客户端维护 `shmPool`（最多 4 块）复用，规避 Binder 1MB 限制。
- **线程分离**：`CameraThread`、`IpcSendThread`、`InferenceWorker-1/2/4`、`SemaphoreWatchdog`、`IpcWatchdog`；UI 主线程不执行推理。
- **Semaphore 背压**：主进程 `tryAcquire()` 限制在途请求数，失败丢帧计数；正常回调、IPC 异常、超时看门狗路径均释放许可。注意：Java Semaphore 是主进程线程级限流，不是跨进程信号量。
- **故障隔离**：`linkToDeath` 监听推理进程死亡，1s 自动重连；3s IPC 超时看门狗清理 pending 并回收共享内存。
- **CameraX 背压**：`STRATEGY_KEEP_ONLY_LATEST`；双进程采用 80ms 发送节流减少排队。
- **I/O 事件链**：摄像头硬件/驱动 → HAL → CameraX 回调 → CameraThread → 任务调度/推理 → UI 更新。App 无法读取底层 IRQ，分析止步于应用层回调与线程唤醒。

## 推理流水线
`前摄采集 → ImageProxy 转 Bitmap（旋转+镜像）→ SCRFD 检测 → 取最高分人脸 → MiniFASNet 活体 → 通过则 5 点对齐 112×112 → EdgeFace 特征提取 → 本地余弦匹配 → UI 与指标记录`

先活体后识别：攻击帧不进入特征提取，省算力并防止污染模板库。

## 目录结构（主要）
```text
app/src/main/
├─ aidl/                  # IInferenceService / IInferenceCallback
├─ assets/                # NCNN 模型
├─ cpp/                   # JNI / NCNN 推理
├─ java/com/example/facedetectdemo/
│  ├─ AppPreferences.kt   # 单/双进程配置（app_prefs / dual_process_enabled）
│  ├─ ui/camera/          # CameraFragment、OverlayView
│  ├─ ui/register/        # 注册与模板管理
│  ├─ ui/status/          # 系统状态页
│  ├─ ui/test/            # 模拟测试与 CSV 导出
│  ├─ ipc/                # InferenceClient / InferenceService
│  └─ data/local/         # MetricsManager、RuntimeConfig
└─ res/layout/
环境与编译
Android Studio（记录实际版本）

Android SDK / Gradle / Kotlin / NDK / CMake 以工程配置为准

真机：HUAWEI SEA-AL10，Android 10（API 29），前置摄像头；SharedMemory 需 API 27+

Python 3 + pandas numpy matplotlib（仅数据分析用）

编译运行：Android Studio 打开工程 → Sync → 连接真机 → Run。
导出 APK：Build > Build Bundle(s)/APK(s) > Build APK(s)，或 ./gradlew assembleDebug / assembleRelease。

模型来源
SCRFD-500M-KPS：https://github.com/deepinsight/insightface

EdgeFace-XXS：https://github.com/otroshi/edgeface（若用 MobileFaceNet 请注明实际来源）

MiniFASNetV2：https://github.com/minivision-ai/Silent-Face-Anti-Spoofing

推理框架：NCNN（JNI/CMake）；模型文件仅用于教学，遵守各自开源许可。

使用说明
授予相机权限，进入“实时预览”对准人脸。

捕获特征后到“人员注册”保存姓名模板；支持改名、删除、清空。

“系统状态”查看 OS 指标；底部按钮切换单/双进程并自动重启。

“模拟测试”切换线程/背压、注入崩溃/超时；开始记录 → 约 10 秒 → 停止 → 导出 CSV。

CSV 位于 Android/data/com.example.facedetectdemo/files/metrics_*.csv。