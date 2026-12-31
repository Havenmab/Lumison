# StarryStream v1 TFLite / XNNPACK POC 结果

日期：2026-12-31；分支：`poc/starry-stream`；模型：StarryStream v1（pinned `967b251bed9dc6a041e422c2f30b7f00a03dd9e5`，FP32 checkpoint sha256 `c02853ad16d929073114a53f604706ac026f42037acb8d623bfad4ed222e247b`）。

## 结论摘要

- **FP32 TFLite（XNNPACK）** 真机约 50–54 ms，未达到 46.44 ms 单块实时预算；与 ORT FP32（mean 45.1 ms）处于同一水平，XNNPACK FP32 没有解决问题。
- **整模型 int8** 在真机上能到 23–25 ms，但精度不可用（真实音频 STFT SNR 仅 17.4 / 0.4 dB 等），主要原因是 encoder/decoder 的循环缓存被量化后误差逐块累积。
- **Bottleneck 混合 INT8**（仅 bottleneck 内卷积做动态 int8，encoder/decoder 保持 FP32）：
  - 模型 14.69 MB（FP32 为 37.58 MB）；
  - 真机 t4：mean 30.0 ms / p95 31.1 ms（1.55x / 1.49x 实时）；t1：mean 29.0 ms / p95 38.3 ms；
  - 真机 16 chunks 对齐：vocals SNR 38.7 dB、vocal_prob SNR 76.9 dB、final_state_max_abs 0.3496、state_err_rms 0.01097；
  - CI 真实音频 2.1 s：Spleeter 38.5 dB、Demucs 32.6 dB；
  - 结论：TFLite/XNNPACK 路线在真机上可以做到实时，混合 INT8 能把精度保持在可用区间；但尚未做听感测试和长时漂移验证。

## 转换工具链

- 最终路线：PyTorch 显式状态 wrapper -> `litert-torch 0.9.0`（`torch 2.6.0+cpu`、`torchao 0.13.0`、`litert-converter 0.1.0`）-> FP32 TFLite。
- 需要把 StarryStream `forward_streaming_step` 中的 `h.amax(dim=2)` 等价替换为 `torch.max(h, dim=2).values`（`litert-torch 0.9` 布局优化没有 `aten.amax` rewriter）。
- 量化：`ai-edge-quantizer 0.6.0` + `ai-edge-litert 2.1.4`；静态量化校准需显式使用 `min_max_update`（默认的 `moving_average_update(0.95)` 会让首个样本主导范围，导致输出饱和为 0）。
- 失败的备选路线：`onnx2tf 2.6.9 flatbuffer_direct`（输出形状错误 / MUL 广播错误 / fp16 SPLIT 不支持）；`litert-torch` 新版（torchao 需 torch>=2.11，CPU wheel 只有 2.6）。

## 真机结果

设备：Xiaomi 25053RP5CC（violin / O1_asic / CP2A.260605.016），Android 17（API 37），arm64-v8a，10 核，16.34 GB RAM。
口径：单块 2048 样本（44.1 kHz 下 46.44 ms）；`runForMultipleInputsOutputs` + 状态 I/O；XNNPACK 开启；不含 STFT/iSTFT/播放管线。

### v0.1（FP32 / 动态 int8 / 仅卷积静态 int8）

| 模型 | 大小 | 真机 t1 mean / p95 | 真机最好 mean / p95 | CI 真实音频 SNR（Spleeter / Demucs） |
|---|---|---|---|---|
| FP32 | 35.84 MiB | 50.2 / 52.4 ms | 50.2 / 52.4 ms | 118.7 / 91.6 dB（vs PyTorch） |
| Dynamic int8（全部卷积） | 10.03 MiB | 23.6 / 24.6 ms | 23.6 / 24.6 ms | 17.4 / 0.4 dB |
| 仅卷积静态 int8 | 10.84 MiB | 24.6 / 26.2 ms | 24.6 / 25.0 ms | 6.1 / -21.8 dB |

### v0.3（FP32 / Bottleneck 混合 INT8）

| 模型 | 大小 | 真机各线程 mean / p95 (ms) | CI x86 t1 / t2 (ms) | 真机 16 chunk 对齐 |
|---|---|---|---|---|
| FP32 | 35.84 MiB | t1 50.7/53.9；t2 51.8/54.2；t3 51.0/52.4；t4 53.3/62.3；t6 52.1/60.2 | 55.4 / 35.1 | 参考基准 |
| Bottleneck 混合 INT8 | 14.01 MiB | t1 29.0/38.3；t2 31.5/33.8；t3 30.2/33.9；t4 30.0/31.1；t6 30.7/36.7 | 42.0 / 29.8 | SNR 38.7 dB；prob 76.9 dB；state max 0.3496 |

真机结果文件：`/storage/emulated/0/Android/data/com.havenmab.lumison.tflitebench/files/starry-tflite-bench-result.txt`。

### v0.4 端到端流式（真实 PCM -> native STFT -> TFLite -> iSTFT -> PCM）

44.1 kHz stereo PCM 资产（Spleeter 尾部 2 s，43 个 2048-frame chunk），native kissfft `StarryStreamDsp` + LiteRT TFLite 模型，8 warmup + 32 measured chunks；不含 ring/mix/重采样/播放。

| 配置 | total mean / p95 (ms) | 实时倍率 mean / p95 | analyze / model / synth (ms) | native model (ms) |
|---|---|---|---|---|
| E2E FP32 t1 | 53.0 / 53.4 | 0.88x / 0.87x | 0.1 / 52.8 / 0.1 | 51.1 |
| **E2E MIXED_INT8 t1** | **28.8 / 29.6** | **1.61x / 1.57x** | **0.1 / 28.6 / 0.1** | **26.9** |
| E2E MIXED_INT8 t2 | 31.5 / 32.7 | 1.47x / 1.42x | 0.1 / 31.3 / 0.1 | 29.6 |
| E2E MIXED_INT8 t3 | 32.0 / 37.1 | 1.45x / 1.25x | 0.1 / 31.9 / 0.1 | 30.1 |
| E2E MIXED_INT8 t4 | 32.4 / 39.0 | 1.43x / 1.19x | 0.1 / 32.3 / 0.1 | 30.5 |
| E2E MIXED_INT8 t6 | 32.6 / 33.9 | 1.42x / 1.37x | 0.1 / 32.5 / 0.1 | 30.7 |

- t1 最佳：p95 29.6 ms，相对 46.44 ms 预算仍有约 **16.8 ms** 余量；线程数增加反而抖动变大。
- 端到端 PCM 域对齐（16 chunks，零初态）：MIXED_INT8 vs FP32 **PCM SNR 45.4 dB**（err_rms 2.15e-4，max_abs 1.06e-3，ref_rms 0.0402）。
- Native DSP 与 Python `StreamingSTFTProcessor` 离线对齐：analyze 135.9 dB、synthesize 139.2 dB、分析->合成恒等重建 137.1 dB；STFT 延迟 3072 样本，加模型前瞻 3 帧 = **6144 样本算法延迟**（44.1 kHz 下 139.3 ms）；按 StarryStream 文档实时分块流式延迟为 8192 样本（185.8 ms）。
- STFT/iSTFT 在本机耗时各约 0.1 ms，端到端瓶颈仍是模型。

## 混合精度分档（本地对齐；模型已发布在 starrystream-litert-poc）

| 量化范围（仅 CONV_2D / DEPTHWISE_CONV_2D 动态 int8） | 大小 | 合成块 SNR | Spleeter SNR | Demucs SNR |
|---|---|---|---|---|
| 全部卷积（dynamic_int8） | 10.03 MiB | 23.6 dB | 17.4 dB | 0.4 dB |
| Bottleneck 全部卷积 | 14.01 MiB | 31.4 dB | 38.5 dB | 32.6 dB |
| FFN only（SwiGLU 频域/点卷积） | 25.89 MiB | 29.7 dB | 39.7 dB | 32.3 dB |
| Attention only（StaticRoPECrossBa） | 32.50 MiB | 44.9 dB | 47.1 dB | 46.0 dB |

保留 encoder/decoder 为 FP32 是精度关键：加入 encoder/decoder 量化后 SNR 会掉到约 17–18 dB 或更低。

## 产物与复现

- 模型/报告预发布：https://github.com/Havenmab/Lumison/releases/tag/starrystream-litert-poc
  - `starry-stream-v1-fp32.tflite`（sha256 `7a50e936...`）
  - `starry-stream-v1-fp32_dyn_bottleneck_int8.tflite`（14,691,776 bytes，sha256 `92b29208d04539b128d3eb4a542e392fe4e51bbf4761bdb9ffb4e5f879f4d325`）
  - 其余分档模型、`report.md`、`report.json`、`parity_chunks_fp32.bin`
- 真机 APK：https://github.com/Havenmab/Lumison/releases/tag/starry-tflite-bench（v0.4，67,523,547 bytes，sha256 `1c1f5004902696910d375bd3f662fc03b1485223c6e9d994d889fc25b99e3772`）
- 端到端 PCM：`e2e_pcm_spleeter_tail2s.f32`（705,600 bytes，44.1 kHz stereo float32）
- 代码：`scripts/starry_stream_litert_poc.py`；workflow：`.github/workflows/starry-stream-litert-poc.yml`；APK 工程：`poc/tflite-bench-app/`；workflow：`.github/workflows/starry-tflite-bench-apk.yml`；native DSP：`app/src/main/cpp/sing/starry_stream_dsp.{h,cpp}`。

## 生产管线接入评估（现有 KaraokeVocalProcessor）

现有链路：`KaraokeVocalProcessor`（Media3 BaseAudioProcessor）内部重采样到 48 kHz，按 4096 帧（85.33 ms）调用 `BandscnetDsp`（kissfft，STFT 2048/hop 512）和 `BandscnetModel`（ONNX Runtime，28 个状态），`LATENCY_SAMPLES=1536`（32 ms），另有多声道 Atmos 的 `MaskDsp` 分支；文档记录的整体延迟约 40–60 ms。

StarryStream profile 差异：44.1 kHz、每步 2048 帧（46.44 ms）、9 个显式状态、TFLite/LiteRT 运行、滑块/旁路/seek 逻辑可沿用；算法延迟 6144 样本（139.3 ms），实时分块延迟 8192 样本（185.8 ms）。

接入所需改动（尚未在 POC 分支完成）：

1. **DSP/JNI/模型桥**：`starry_stream_dsp.{h,cpp}` 已在 `app/src/main/cpp/sing/`，bench APK 直接编译同一份源码 + 生产 kissfft 并验证；生产侧还需新增 JNI 包装、CMake target、`StarryStreamDsp.kt`、`StarryStreamModel.kt`（LiteRT Interpreter + 9 状态双缓冲 + reset）。
2. **处理器参数化**：`KaraokeVocalProcessor` 里 45 处直接引用 `BandscnetDsp.{SAMPLE_RATE,BLOCK,LATENCY_SAMPLES,INPUT_SIZE,OUTPUT_SIZE,...}`，需抽成模型 profile（采样率/块长/延迟/张量大小），并同步重采样目标率、`stemReadyEnd` 与 `writeStemsLocked` 的延迟偏移（Starry：输出块覆盖 `[start - 6144, start - 4096)`，写位置 `start - 6144`）、ring/淡入淡出/饿死阈值等按模型采样率推导。
3. **多声道/Atmos**：StarryStream 为 44.1 kHz 立体声；当前 12 声道 Atmos 走 `MaskDsp`（48 kHz 假设）。接入时需保留 Band-SCNet 处理多声道，或 StarryStream 模式仅立体声旁路/回退。
4. **延迟**：StarryStream 实时延迟 185.8 ms，明显高于当前约 40–60 ms；对卡拉 OK 歌词/唇音同步的影响需产品侧确认（这是接入前最大的 UX 风险）。
5. **模型与许可**：混合模型 14.69 MB（Band-SCNet 约 5 MB）；StarryStream 代码 MIT，权重 Modified MIT，对外需署名 “Powered by StarryStream by Mrs4s”；现有模型导入路径只认 `band_scnet.onnx`，需增加引擎选择/校验/导入或内置资产策略。
6. **CPU/线程**：MIXED_INT8 t1 单核约 62% 实时占用（28.8/46.44 ms），t1 比 t2–t6 更稳；LiteRT 运行时与模型会增加 APK 体积（bench APK 约 65 MB，其中模型 14.69 MB、FP32 37.58 MB）；生产包可只带混合模型。
7. **精度**：设备端 PCM SNR 45.4 dB（0.74 s 尾段）、STFT SNR 38.7 dB；CI 全段 Spleeter 38.5 dB、Demucs 32.6 dB；尚未听感验收、整曲长时漂移和与 Band-SCNet 的主观对比。

## 待确认

- 听感测试：38.7 dB（STFT）/ 45.4 dB（PCM）是相对 FP32 的误差，尚未转成音频做主观/客观分离质量评估。
- 长时稳定性：真机 parity/benchmark 只跑 16–40 个 chunk（约 0.74–1.86 s），CI 跑 2 s 尾段；整首歌/数分钟下的状态漂移和音质尚未验证。
- 生产接入：上述 processor profile 化、JNI/模型桥、多声道降级与模型导入/许可尚未落地；当前 native DSP 仅在 bench APK 中编译运行。

## 生产接入（分支实现）

- `poc/starry-stream` 已完成替换：移除 Band-SCNet（`BandscnetDsp/Model`、native `bandscnet_dsp`/`mask_dsp`、`MaskDsp`）与 ONNX Runtime 依赖/ProGuard；仅保留 StarryStream 单引擎。
- 模型内置：`app/src/main/assets/starry-stream-v1-fp32_dyn_bottleneck_int8.tflite`（缓存到 `files/karaoke/starry_stream_v1_mixed.tflite`）；`KaraokeVocalProcessor` 改为 44.1 kHz / 2048 帧 / 延迟 6144 样本。
- 多声道（Dolby Atmos）已支持：立体声走原路径；3–16 声道由 `StarryMaskDsp` + `StarryMaskResampler` + BS.775 下混处理（模型只看立体声下混，标量 mask 套每个声道；12ch 48k↔44.1k 往返 SNR 104.3 dB，host mask 恒等/对齐 136–137 dB）。旧 12ch `ringMask` 非 2 的幂问题一并修正。
- 速度修复：Media3 sink 无输入反压时 ring 溢出丢帧导致“加速/追赶”；增加 ring 有界背压（2 s 水位）+ arm 500 ms 宽限 + EOS/buildTail 与 96/192k Long 运算修复。JVM harness：44.1k 逐样本一致、48/96/192k 帧数 1:1、drops/unemitted=0。
- 新增 native `starry_stream_dsp`（kissfft STFT/iSTFT + JNI）、Kotlin `StarryStreamDsp` / `StarryStreamModel`（LiteRT，XNNPACK 单线程，9 状态双缓冲/reset）；`KaraokeSettingsScreen` 改为内置模型信息并展示 “Powered by StarryStream by Mrs4s”。
- 说明见 `docs/sing-starry-stream-integration.md`。
- 独立 applicationId 的集成测试 APK：`com.havenmab.amclient.starrypoc`，发布在 `starry-integration` 预发布（`starry-integration-poc-arm64.apk`，sha256 `f782e583e0b68a30820e81c88ff35dc1ad176c92717772f891fcacbd9745c8b1`），与主应用并存安装。
- 仍待真机验证：生产 `KaraokeVocalProcessor` 播放链路（resampler/ring/Media3）、听感、185.8 ms 延迟的歌词同步体验、整曲长时稳定性；Atmos 多声道 12ch 重采样 CPU/发热与真实听感；速度修复后 `ring full`/`drops` 是否消失。
