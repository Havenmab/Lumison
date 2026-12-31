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
- 真机 APK：https://github.com/Havenmab/Lumison/releases/tag/starry-tflite-bench（v0.3，66,622,283 bytes，sha256 `e52b1545...`）
- 代码：`scripts/starry_stream_litert_poc.py`；workflow：`.github/workflows/starry-stream-litert-poc.yml`；APK 工程：`poc/tflite-bench-app/`；workflow：`.github/workflows/starry-tflite-bench-apk.yml`。

## 待确认

- 听感测试：38.7 dB 是 STFT 域相对 FP32 的误差，尚未转成音频做主观/客观分离质量评估。
- 长时稳定性：真机 parity 只跑 16 个 chunk（约 0.74 s），CI 跑 2 s 尾段；整首歌/数分钟下的状态漂移和音质尚未验证。
- 端到端预算：混合 INT8 留出约 15–16 ms 给 STFT/iSTFT 与播放管线；需在实际管线中验证。

