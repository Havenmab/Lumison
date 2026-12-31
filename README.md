# Lumison

[![Build](https://github.com/Havenmab/Lumison/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/Havenmab/Lumison/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/license-AGPL--3.0--only-blue.svg)](LICENSE)

Lumison 是基于 [MeiloX](https://github.com/MeiloX/MeiloX) 改造的第三方 Apple Music Android 客户端。

> 本项目不是 Apple 官方客户端，与 Apple 无任何关联。

## 功能

### Apple Music 在线服务

- **登录**：支持在 App 内登录 Apple 账户。
- **浏览与搜索**：首页推荐、新发现、广播、资料库（播放列表 / 艺人 / 专辑 / 歌曲 / 最近播放）、目录与资料库搜索。
- **详情页与管理**：专辑页、艺人页（含全部作品与动态头图）、将歌曲设为喜爱；支持动态封面与动态头图。
- **歌词**：优先使用 Apple Music 官方 TTML 歌词（逐字、翻译、注音），没有官方歌词时回退到 [amll-ttml-db](https://github.com/amll-dev/amll-ttml-db)。

### 播放与音质

- **在线音质**：高效 AAC、高质量 AAC 256 kbps、ALAC 无损（最高 24 bit / 48 kHz）、高解析度无损（最高 24 bit / 192 kHz）与 Dolby Atmos（E-AC-3 JOC）。
- **空间音频**：通过「空间音频」开关请求 Dolby Atmos。
- **均衡器**：10 段均衡器。
- **音量平衡**：自动平衡不同歌曲的响度。

### 歌曲过渡

- **模式**：自动过渡（AutoMix）与交叉淡入淡出。
- **效果**：增益、滤波、延迟、混响、Repeater 等 DSP，以及 Dolby Atmos 空间化路径上的过渡调度。

### 唱歌

- 内置 [StarryStream](https://github.com/MeteorProject/StarryStream) 流式人声分离引擎（混合 INT8，LiteRT）。
- 播放器内的唱歌按钮和滑块可开关唱歌功能，或调节人声消除强度。
- 支持 44.1 / 48 / 96 / 192 kHz 重采样；支持 Dolby Atmos 的人声消除。

### 歌词与界面

- 基于 [LyricKt](https://github.com/Zennmn/LyricKt) 的歌词渲染：逐字高亮、翻译与发音、字重与字号，支持播放器竖屏、平板布局。
- 系统歌词、悬浮歌词、蓝牙歌词与状态栏歌词（ColorOS、Flyme、SuperLyric / Lyricon 等，取决于系统与设备支持）。
- [Glasmio](https://github.com/NEORUAA/Glasmio) 液态玻璃材质与 iOS 风格动效；手机/平板自适应布局、顶部/底部导航与侧边栏、迷你播放器。

## 构建

### 环境要求

| 项 | 要求 |
| --- | --- |
| JDK | 21 |
| Android SDK | `platforms;android-37.1`、`platforms;android-37.2`、`build-tools;37.0.0`、`ndk;27.1.12297006`、`cmake;3.22.1` |
| Glasmio | 默认从源码构建，需要固定提交的 Glasmio 源码（见下） |
| Rust 工具链 | stable + `aarch64-linux-android` target；首次构建前运行 `scripts/build-codecs-native.sh` |

### 快速开始

```bash
git clone https://github.com/Havenmab/Lumison.git
cd Lumison

# 1) Glasmio 源码：默认 glasmio.source=true，要求 ../Glasmio 检出到该提交
git clone https://github.com/NEORUAA/Glasmio.git ../Glasmio
(cd ../Glasmio && git checkout 7dcec5a4e0170f0fd78aa5aa8fc0155b735a5c7d)
# 也可复制到其他位置并用 -Pglasmio.sourceDir=/绝对路径/Glasmio 指定

# 2) 构建 ALAC / E-AC-3 解码 JNI 库（MIT Rust crates）
rustup target add aarch64-linux-android
scripts/build-codecs-native.sh

# 3) 指向 Android SDK（放在仓库根目录的 local.properties）
echo "sdk.dir=/path/to/Android/Sdk" > local.properties

# 4) 构建 debug APK
./gradlew :app:assembleDebug
```

- Debug 产物：`app/build/outputs/apk/debug/app-debug.apk`。

### Release 构建

```bash
./gradlew :app:assembleRelease \
  -Pmei.extractNativeLibs=true \
  -x lintVitalAnalyzeRelease -x lintVitalReportRelease -x lintVitalRelease \
  --no-daemon --build-cache
```

- 需要配置签名：`.secrets/release-keystore.properties`。

## 项目结构

```text
app/                     Android 应用模块
  src/main/java/com/ljyh/mei/
    playback/              播放服务、双 deck、过渡控制、音量平衡、音频输出
    playback/automix/      自动过渡 DSP 与桥接
    playback/soundcheck/   音量平衡响度分析、增益处理与缓存
    sing/                  唱歌
    source/apple/          Apple Music 登录、amp-api 与播放解析
    source/apple/engine/   Hiro 登录/密钥/流式解密接线
    source/lyrics/         歌词来源与解析
    ui/                    Compose 界面
    widget/                桌面小组件
    mcp/                   本地 MCP 服务
  src/main/java/app/cadence/backend/   保留的 Cadence MIT 流式/容器工具与解码包装
  src/main/java/com/ljyh/mei/source/apple/hiro/   Hiro/Kotone 协议 Kotlin 移植
  src/main/cpp/            StarryStream DSP / 多声道掩码、kissfft 与 native 音频输出
native/                  ALAC / E-AC-3 解码 Rust 源码与 JNI 包装（MIT）
automix/                 自动过渡决策、规划与调度模块
lyrics/                  LyricKt 歌词模块
docs/                    接入记录、实测报告与排障文档
scripts/                 引擎库拉取、CI、签名与诊断辅助脚本
```

## 致谢

Lumison 的诞生离不开以下开源项目与贡献者（排名不分先后）：

- [MeiloX](https://github.com/MeiloX/MeiloX)：本项目的上游基础与改造起点；
- [Mei](https://github.com/ljyh223/Mei)：迁移前的 Android 上游项目；
- [MeloX](https://github.com/youshen2/MeloX)：iOS 实现及产品参考；
- [Glasmio](https://github.com/NEORUAA/Glasmio)：液态玻璃材质、组件与动效框架；
- [LyricKt](https://github.com/Zennmn/LyricKt)：歌词渲染与歌词模型；
- [amll-ttml-db](https://github.com/amll-dev/amll-ttml-db)：高质量逐字歌词数据；
- [Hiro](https://github.com/SyngUp/Hiro) / [Kotone](https://github.com/SyngUp/Kotone)：Apple Music 登录、设备供应、FairPlay 密钥交换与 fMP4 解密协议（经 Fantastic-Android 的 Kotlin/JCA 移植引入）；
- [Cadence](https://github.com/dstdoll/cadence)：保留的流式缓存/容器工具与 ALAC/E-AC-3 解码器（MIT）；
- [And-Mix](https://github.com/yuanxiaona09/And-Mix)：自动过渡的决策表、过渡样式与 DSP 参考实现；
- [StarryStream](https://github.com/MeteorProject/StarryStream)：内置唱歌人声分离模型与流式 STFT/iSTFT 参考实现（Powered by StarryStream by Mrs4s）；
- [kissfft](https://github.com/mborgerding/kissfft)：唱歌模型所使用的快速傅里叶变换实现；
- [Lyricon](https://github.com/tomakino/lyricon)：系统歌词桥接与歌词模型；
- [SuperLyricApi](https://github.com/HChenX/SuperLyricApi)：系统歌词发布接口；
- 以及 AndroidX、Media3、Kotlin、Hilt、KSP、OkHttp、Coil、Room、LiteRT（TensorFlow Lite）等开源依赖及其贡献者，在此一并表达感谢。

## 许可证与声明

- 本项目以 **AGPL-3.0-only** 发布，见 [LICENSE](LICENSE)。基于 [MeiloX](https://github.com/MeiloX/MeiloX) 的衍生代码同时按 GPL-3.0 提供，见 [licenses/GPL-3.0.txt](licenses/GPL-3.0.txt)。分发 APK 时须按 AGPL 提供完整对应源码，包括 `lyrics/` 的源码与改动说明。
- 第三方组件、字体与素材的版权和许可声明见 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES)。
- **解密与 Apple 条款**：当前实现不再分发 Apple FairPlay / StoreServices 预编译库；登录/密钥/解密由 `source/apple/hiro/` 的纯 Kotlin Hiro 协议移植完成，ALAC/E-AC-3 解码由仓库内 MIT Rust 解码器构建。绕过 FairPlay 与使用 Apple 私有接口仍可能受 Apple 服务条款及反规避规定约束，使用或分发前请自行评估。
- **Apple 字体与素材**：SF Pro 字体、Apple Music Sing 图标等 Apple 资产仅供个人研究、学习之用，公开分发前请自行复核 Apple 的许可条款。
- 本项目与 Apple 无关联，不是 Apple 官方客户端，仅供学习、研究与个人使用；请自行确保使用行为符合 Apple 服务条款与当地法律。
