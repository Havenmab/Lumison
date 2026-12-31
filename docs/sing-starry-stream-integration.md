# StarryStream v1 实时人声分离接入

唱歌（Karaoke）引擎已从 Band-SCNet（ONNX Runtime，48 kHz / 4096 帧）切换为内置的 **StarryStream v1**（bottleneck 混合 INT8，LiteRT/TFLite，44.1 kHz / 2048 帧）。

## 数据流

    ExoPlayer 解码 → KaraokeVocalProcessor (Media3 BaseAudioProcessor)
                     ├─ 立体声（2ch）：任意 8k–192k ↔ 44.1 kHz 由 PolyphaseResampler 双向重采样
                     ├─ 多声道（3..16ch，如 Atmos 7.1.4）：StarryMaskResampler 逐声道双向重采样 +
                     │    BS.775 立体声下混送给模型，maskDsp 把模型 mask 套到每个声道（保持声场）
                     ├─ 2048 帧块 → StarryStreamDsp.analyze（kissfft STFT，4096 点 / hop 1024）
                     ├─ StarryStreamModel.process（LiteRT/TFLite，10 入 / 11 出，9 个显式状态）
                     ├─ StarryStreamDsp.synthesize / StarryMaskDsp.apply（iSTFT + 重叠相加）
                     └─ in - (1 - level) * vocal → PCM

模型固定算法延迟 6144 样本（139.3 ms：STFT/iSTFT 3072 + 模型前瞻 3 帧 3072），实时分块流式延迟 8192 样本（185.8 ms）。

## 代码分布

| 层 | 文件 | 说明 |
|---|---|---|
| native DSP | `app/src/main/cpp/sing/starry_stream_dsp.{h,cpp}` | 流式 STFT/iSTFT，与 `StreamingSTFTProcessor` 对齐（离线校验 analyze 135.9 dB / synthesize 139.2 dB / 恒等重建 137.1 dB） |
| native JNI | `app/src/main/cpp/sing/starry_stream_jni.cpp` | `com.ljyh.mei.sing.StarryStreamDsp` |
| native 多声道 mask | `app/src/main/cpp/sing/starry_mask_dsp.{h,cpp}` | 44.1 kHz N 声道 STFT + 6144 下混历史对齐 + 标量 mask 套每声道 + iSTFT（host 恒等/对齐 136–137 dB，12ch mask ~2.3 ms/块 x86） |
| native 多声道 JNI | `app/src/main/cpp/sing/starry_mask_jni.cpp` | `com.ljyh.mei.sing.StarryMaskDsp` |
| 构建 | `app/src/main/cpp/CMakeLists.txt` | 目标 `starry_stream_dsp` 与独立的 `starry_mask_dsp`（均复用 `sing/kissfft`） |
| Kotlin DSP | `app/src/main/java/com/ljyh/mei/sing/StarryStreamDsp.kt` | JNI 封装与常量 |
| Kotlin 多声道 | `app/src/main/java/com/ljyh/mei/sing/StarryMaskDsp.kt` | `StarryMaskDsp` JNI 封装 + `StarryMaskDownmix`（BS.775，与旧实现同权重）+ `StarryMaskResampler`（任意 N 声道 48k↔44.1k，与 `PolyphaseResampler` 同算法） |
| 模型 | `app/src/main/java/com/ljyh/mei/sing/StarryStreamModel.kt` | LiteRT `Interpreter`、10 入 11 出、9 状态双缓冲、reset；XNNPACK 单线程（真机 t1 最佳） |
| 模型资产 | `app/src/main/assets/starry-stream-v1-fp32_dyn_bottleneck_int8.tflite` | 内置 14,691,776 bytes，sha256 `92b29208d04539b128d3eb4a542e392fe4e51bbf4761bdb9ffb4e5f879f4d325`；运行时复制到 `files/karaoke/starry_stream_v1_mixed.tflite` |
| 处理器 | `app/src/main/java/com/ljyh/mei/sing/KaraokeVocalProcessor.kt` | ring/worker/seek-flush/饥饿回退/遮掩/混音、ring 有界背压；立体声直通 / 多声道 mask 分支；`LATENCY_SAMPLES=6144`、`BLOCK=2048` |
| 设置页 | `app/src/main/java/com/ljyh/mei/ui/screen/setting/KaraokeSettingsScreen.kt` | 仅展示内置模型大小与 StarryStream 署名 |

## 已知行为/限制

- 支持 2–16 声道 PCM（16-bit 或 float）与 8k–192 kHz；USB BitPerfect 路径仍旁路，输出原声。
- 立体声：44.1 kHz 源无重采样；48/96/192 kHz 源重采样到 44.1 kHz 再回到设备采样率。
- 多声道（Dolby Atmos 7.1.4 为 12 声道）：模型只看 BS.775 立体声下混，mask 按 bin/帧标量套到每个声道，空间布局不变；声道顺序沿用 Android/Dolby 解码器惯例（FL, FR, FC, LFE, BL, BR, SL, SR, TFL, TFR, TBL, TBR）。5.1.2(8ch) 与 7.1(8ch) 仅凭声道数无法区分，高度声道按环绕权重 0.5 处理；>22.05 kHz 内容经 44.1 kHz 模型域滤除；LFE 不参与下混，但共享 bin 的 LFE 内容可能被部分移除。
- 多声道 CPU：`StarryMaskResampler` 逐声道重采样是最大开销（x86 12ch 双向约 2.2 ms/块，手机 3–6× 慢估算 6–13 ms/块）；若真机余量不足，备选为 native 重采样、限制 8/12 声道或缩短 sinc 抽头。
- 多声道 ring 为 `1<<17` 帧（约 2.97 s），输出上限 8192 帧；立体声 ring `1<<18`（约 5.9 s）。`onConfigure` 仅对编码/采样率/声道数超出 2–16 的场景整段旁路。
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

预算 46.44 ms/块；STFT/iSTFT 各约 0.1 ms，瓶颈是模型。POC 阶段的模型转换、量化对比与基准测试记录不再随分支保留（原 `poc/` 与 benchmark 脚本/workflow 已清理，可在 git 历史中查看）。

## 构建与验证

- Native 目标 `starry_stream_dsp` / `starry_mask_dsp` 随 `:app:assembleDebug` 编译，产物 `lib/arm64-v8a/libstarry_stream_dsp.so`、`lib/arm64-v8a/libstarry_mask_dsp.so`。
- 真机验证：播放 44.1 kHz / 48 kHz 曲目，打开唱歌开关（首播/切歌/seek/开关/滑块），确认无爆音、无残响、延迟可接受；如有 adb 可查看 `KaraokeProcessor` 的 `karaoke engine ready`、`karaoke timing: inference=... ms/block (budget 46.4 ms)` 日志。
- Atmos 验证：播放 7.1.4 / 5.1 曲目，开唱歌确认各声道内容仍从对应扬声器/耳机声道输出（声场不变）、无爆音、CPU/发热可接受；`KaraokeProcessor` 日志应有 `karaoke ready: 48000 Hz 12 ch` 与 `karaoke multichannel mask: 12 ch ...`。

## 偶发“加速/鬼畜/追赶进度”根因与修复

- 根因（已用真实 Kotlin 处理器 + Media3 1.11.1 JVM 回放复现）：人声轨未就绪的无输出窗口里，处理器消费输入却不产输出；Media3 `DefaultAudioSink.handleBuffer` 只要 `inputBuffer` 被消费就返回 true，sink 没有输入反压，解码器继续把 PCM 灌进 ring。StarryStream 首块需 4 块/8192 帧（约 186–245 ms，旧引擎约 100 ms），ring（`1<<18`≈5.9 s）灌满后 `pushInputLocked` 丢弃输入帧 → 内容时间轴跳段，听感即加速/追赶。旧代码 44.1 kHz / 8 s 回放实测丢 80,416 帧（1.82 s）、`ring full` 40 次。
- 修复：ring 积压到 `BACKPRESSURE_FRAMES`（2 s = 88,200 模型帧）后不再消费 `inputBuffer`（把未消费输入留给 Media3 重试，形成反压），同时照常从 ring 排出已就绪人声；重采样路径按输入率换算并只读部分输入。另加 arm 首块 500 ms starve 宽限（之后 250 ms）、`buildTail` 按设备帧 Long 容量分配、修复 96/192 kHz 下 `ensureBufModel`/`ensureDevMix` 的 Int 乘法溢出。ring 大小与 6144/8192 延迟常数未改。
- 验证（JVM harness，真实 Kotlin 处理器 + Media3 common 1.11.1 类）：修复后 44.1 kHz 逐样本 mismatch=0；48/96/192 kHz 帧数 1:1、`drops=0`、`unemitted=0`；多声道 12ch 44.1k 逐样本 exact、48/96/192k 帧数 1:1；12ch 48k 背压 488 次无丢帧/无死锁。
- 诊断日志（tag `KaraokeProcessor`，release 也输出低噪事件/异常流）：`karaoke flow:` 保留旧字段并追加 `outRead/inWrite/stemReady/src/out/unemitted/drops/dropCalls/starve/backpressure/maxBacklog/inferMs/active/armed`；新增 `karaoke first stems`、`karaoke starve`、`karaoke engine ready (... ms)`、`karaoke eos` 等；`karaoke ring full` 增加累计计数。若真机 `inference` 长时间 >46.4 ms/块，会表现为欠载/慢放（不会快进），需进一步降低模型耗时或调整水位。
