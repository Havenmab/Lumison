# StarryStream v1 实时人声分离接入

唱歌（Karaoke）引擎已从 Band-SCNet（ONNX Runtime，48 kHz / 4096 帧）切换为内置的 **StarryStream v1**（bottleneck 混合 INT8，LiteRT/TFLite，44.1 kHz / 2048 帧）。

## 数据流

    ExoPlayer 解码 → KaraokeVocalProcessor (Media3 BaseAudioProcessor)
                     ├─ 44.1 kHz 立体声（其它采样率由 PolyphaseResampler 内部双向重采样；多声道直接旁路）
                     ├─ 2048 帧块 → StarryStreamDsp.analyze（kissfft STFT，4096 点 / hop 1024）
                     ├─ StarryStreamModel.process（LiteRT/TFLite，10 入 / 11 出，9 个显式状态）
                     ├─ StarryStreamDsp.synthesize（iSTFT + 重叠相加）
                     └─ in - (1 - level) * vocal → PCM

模型固定算法延迟 6144 样本（139.3 ms：STFT/iSTFT 3072 + 模型前瞻 3 帧 3072），实时分块流式延迟 8192 样本（185.8 ms）。

## 代码分布

| 层 | 文件 | 说明 |
|---|---|---|
| native DSP | `app/src/main/cpp/sing/starry_stream_dsp.{h,cpp}` | 流式 STFT/iSTFT，与 `StreamingSTFTProcessor` 对齐（离线校验 analyze 135.9 dB / synthesize 139.2 dB / 恒等重建 137.1 dB） |
| native JNI | `app/src/main/cpp/sing/starry_stream_jni.cpp` | `com.ljyh.mei.sing.StarryStreamDsp` |
| 构建 | `app/src/main/cpp/CMakeLists.txt` | 目标 `starry_stream_dsp`（复用 `sing/kissfft`） |
| Kotlin DSP | `app/src/main/java/com/ljyh/mei/sing/StarryStreamDsp.kt` | JNI 封装与常量 |
| 模型 | `app/src/main/java/com/ljyh/mei/sing/StarryStreamModel.kt` | LiteRT `Interpreter`、10 入 11 出、9 状态双缓冲、reset；XNNPACK 单线程（真机 t1 最佳） |
| 模型资产 | `app/src/main/assets/starry-stream-v1-fp32_dyn_bottleneck_int8.tflite` | 内置 14,691,776 bytes，sha256 `92b29208d04539b128d3eb4a542e392fe4e51bbf4761bdb9ffb4e5f879f4d325`；运行时复制到 `files/karaoke/starry_stream_v1_mixed.tflite` |
| 处理器 | `app/src/main/java/com/ljyh/mei/sing/KaraokeVocalProcessor.kt` | ring/worker/seek-flush/饥饿回退/遮掩/混音；`LATENCY_SAMPLES=6144`、`BLOCK=2048` |
| 设置页 | `app/src/main/java/com/ljyh/mei/ui/screen/setting/KaraokeSettingsScreen.kt` | 仅展示内置模型大小与 StarryStream 署名 |

## 已知行为/限制

- 仅支持立体声 PCM（16-bit 或 float）；多声道（Dolby Atmos）与 USB BitPerfect 路径旁路，输出原声。
- 44.1 kHz 源无重采样；48/96/192 kHz 源重采样到 44.1 kHz 再回到设备采样率。
- 相比旧 Band-SCNet（模型延迟 32 ms、文档整体 40–60 ms），StarryStream 的实时流式延迟约 185.8 ms；歌词/唇音同步需要听感确认。
- 精度：设备端 16 chunk PCM 域 SNR 45.4 dB / STFT 域 38.7 dB（vs FP32）；CI 2 s 尾段 Spleeter 38.5 dB / Demucs 32.6 dB。尚无整曲长时与主观听感结论。
- 模型/代码许可：代码 MIT，权重 Modified MIT；界面上必须保留 "Powered by StarryStream by Mrs4s"，见 `licenses/starrystream-*.txt` 与 `THIRD_PARTY_NOTICES`。
- 删除的组件：Band-SCNet（`BandscnetDsp/BandscnetModel`、native `bandscnet_dsp`/`mask_dsp`）、`MaskDsp`、ONNX Runtime 依赖及 ProGuard keep。

## 性能参考（Xiaomi 25053RP5CC，Android 17）

| 端到端（真实 PCM → STFT → 模型 → iSTFT） | mean / p95 | 实时倍率 |
|---|---|---|
| FP32 t1 | 53.0 / 53.4 ms | 0.88x / 0.87x |
| MIXED_INT8 t1 | 28.8 / 29.6 ms | 1.61x / 1.57x |
| MIXED_INT8 t4 | 32.4 / 39.0 ms | 1.43x / 1.19x |

预算 46.44 ms/块；STFT/iSTFT 各约 0.1 ms，瓶颈是模型。详细 POC 记录见 `poc/TFLITE_POC_RESULTS.md`。

## 构建与验证

- Native 目标 `starry_stream_dsp` 随 `:app:assembleDebug` 编译，产物 `lib/arm64-v8a/libstarry_stream_dsp.so`。
- 真机验证：播放 44.1 kHz / 48 kHz 曲目，打开唱歌开关（首播/切歌/seek/开关/滑块），确认无爆音、无残响、延迟可接受；如有 adb 可查看 `KaraokeProcessor` 的 `karaoke engine ready`、`karaoke timing: inference=... ms/block (budget 46.4 ms)` 日志。

