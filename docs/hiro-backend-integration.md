# Hiro 解密后端接入（替代 Cadence 引擎）

状态：2026-12-31，`feat/hiro-backend` 分支；代码已落地，等待首次 CI 编译与真机/真实账号验证。
上游参考：
- [SyngUp/Hiro](https://github.com/SyngUp/Hiro) @ `d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf`（AGPL-3.0-only），通过 [Fantastic-Android](https://github.com/Fantastic-Music/Fantastic-Android) 的 Kotlin/JCA 移植（commit `ef2ca9f`，AGPL-3.0-only）引入；
- [SyngUp/Kotone](https://github.com/SyngUp/Kotone) @ `ed1618b640e09cccba9c447673118d2ca8119ea2`（MIT）；
- 保留的 MIT 流式/容器工具与 ALAC/E-AC-3 解码器来自 [dstdoll/cadence](https://github.com/dstdoll/cadence) @ `63cdde0d682d86605dbe36b958a6d5481ca6af31`。

## 目标与边界

把整首播放的登录、设备供应、FairPlay SPC/CKC 密钥获取与 fMP4 `cbcs` 解密从 Cadence 的 Apple 专有原生库，换成纯 Kotlin（JCA/OkHttp/`org.json`）实现：

- **不再分发或加载 Apple 二进制**：没有 `libCoreADI/CoreFP/CoreLSKD/libandroidappmusic/...`，也不需要 `scripts/fetch-cadence-native.sh` 与 `javacpp`；
- **不再受 4 KB 页对齐限制**：`HiroMp4Decrypt` 是纯 Kotlin，ALAC/E-AC-3 JNI 库以 `-Wl,-z,max-page-size=16384` 编译；
- **保留现有播放/缓存/界面**：`StreamCache`、`ClearStream`、`ClearStreamReader`、`HlsMediaParser`、`HlsVariants`、`WrapperKeyClient`、`AppleCatalog` 与 `MusicService` 的 Media3 管线沿用；`LocalAudioDecoder` / `AlacAudioRenderer` / `Eac3AudioRenderer` 继续用同一套 `NativeAlac`/`NativeEac3` JNI 签名，但改为加载新的 `libcadence-codecs.so`。

## 数据流

```text
Apple ID + 密码 + 6 位验证码
  → HiroStoreClient（Android Store 协议，UA Music/7.0.3 Android/14 model/Pixel 8 build/1626 (dt:66)）
  → ADI/StoreServices 设备供应 → SAP 登录 → AMP token（apiToken + media-user-token）
  → HiroAppleMusicSession 写入 AppleMusicCredentials（amp-api 凭据）
  → 播放时 HiroEngine.manifestUrl(adamId) 走 webPlayback 取 HLS master URL
  → AppleStreamResolver/WrapperKeyClient 选 rendition（沿用现有音质策略）
  → StreamCache 按段取密文 → HiroSegmentSource/HiroMp4Decrypt
      → HiroEngine.contentKey(adamId, keyUri)：SPC → /music/fps → CKC → AES-128 内容密钥
      → Kotlin cbcs 解析 tenc/trun/senc，AES-128-CBC 解密样本（同长度输出）
  → clear fMP4 缓存 → Media3 播放；ALAC/E-AC-3 由 libcadence-codecs.so 解码。
```

## 代码分布

| 路径 | 作用 |
|---|---|
| `app/src/main/java/com/ljyh/mei/source/apple/hiro/` | Hiro/Kotone 的 Kotlin/JCA 移植层（25 个文件：登录/设备/ADI/SAP/SPC/CKC/AMP/SubPlayback/CBCS/工具）；UA 已改为官方 Music 7.0.3 |
| `app/src/main/java/com/ljyh/mei/source/apple/engine/HiroEngine.kt` | 账号/会话/令牌/授权/内容密钥缓存；`ensureStarted/storefront/mediaUserToken/manifestUrl/contentKey/contentKeyDefaultIv/resetAccountState`；AES-256-GCM + AndroidKeyStore 持久化到 `noBackupFilesDir/hiro-account-session.enc` |
| `app/src/main/java/com/ljyh/mei/source/apple/engine/HiroAppleMusicSession.kt` | 账号界面登录状态机（`startSignIn/submitCode`、`NativeSignInState`），替代 `NativeAppleMusicSession` |
| `app/src/main/java/com/ljyh/mei/source/apple/engine/HiroSegmentSource.kt` | `SegmentSource` 实现：CDN 拉取 + 段 key 预取 + 调 `HiroMp4Decrypt` |
| `app/src/main/java/com/ljyh/mei/source/apple/engine/HiroMp4Decrypt.kt` | 纯 Kotlin `clearInit`（去 `sinf/pssh`、`enca/encv→frma` 明文 codec）与 `clear()`（`moof/tfhd/trun/trex/tenc/senc`、`cbcs` 子样本/模式化 AES-128-CBC，同长度） |
| `app/src/main/java/com/ljyh/mei/source/apple/engine/AppleStreaming.kt` | 改为注入 `HiroEngine`、`HiroSegmentSource`；优先用 Hiro 的 `manifestUrl`，失败再回退目录 `enhancedHls`；移除了 16KB 页提前返回 |
| `app/src/main/java/com/ljyh/mei/source/apple/engine/DecryptingAppleMusicBackend.kt` | 只走流式播放（不再回退 Cadence 落地/`m4p` 解密） |
| `native/cadence-alac/`、`native/cadence-eac3/`、`native/cadence-codecs-rs/` | 独立 MIT Rust 解码器与 10 个既有 JNI 符号的 cdylib；`scripts/build-codecs-native.sh` 编译 staging |
| `app/src/main/java/app/cadence/backend/api/{Alac,Eac3}Codec.kt`、`app/cadence/playback/*` | 保留的 MIT 解码器包装与 Media3 renderer（仅 JNI 载入名改为 `cadence-codecs`） |
| `app/src/main/java/app/cadence/backend/engine/{media,stream}/`（精简后 14 个文件） | 保留的 MIT 纯 Kotlin 工具：`Http`、`HlsVariants`、`Quality`、`WrapperKeyClient`、`KeyPlan`、`Track`、`Mp4Integrity`、`NativeLibrary` 与 `StreamCache`/`ClearStream`/`HlsMedia`/`StreamLayout`；所有 Apple 原生包装与 `Native*`/`StreamPlayback`/`DownloadEngine` 等已删除 |

## 构建

- 工作流 `build.yml` / `build-debug.yml`：移除 Cadence Apple 库缓存与 `fetch-cadence-native.sh`，改为安装 Rust `aarch64-linux-android` target 并运行 `scripts/build-codecs-native.sh`；
- `app/build.gradle.kts`：移除 `cadenceEngineStaged`、`org.bytedeco:javacpp` 条件依赖与 Apple 打包注释；native 库默认压缩（`extractNativeLibs=true`）；
- `app/proguard-rules.pro`：只保留 `NativeAlac`/`NativeEac3` 的 native 方法 keep，移除 `NativeWrapper/NativeDrm/NativeAuth` 与 `org.bytedeco` 规则；
- 移除 `scripts/fetch-cadence-native.sh`、`scripts/cadence-native.sha256`、`scripts/build-cadence-native.sh` 与 `patches/cadence-native-*.patch`。

## 当前限制与待验证

1. **未做真实账号/真机验收**：登录、2FA、设备槽、MPS/FPS、SPC/CKC、WebPlayback、真实 ALAC/E-AC-3 段解密都只做了离线/合成向量验证（Hiro 的 12 组 cbcs 向量全过）；首次 CI 也是 Rust 编解码库的首次真正编译。
2. **登录 2FA**：UA 已对齐官方 Music 7.0.3（build 1626），但目前 Hiro 登录回调只接受受信设备 6 位码并拒绝短信/电话选项；`HiroSmsLogin.kt` 的 IDMSA UA 仍为旧 `AppleMusic/6.0`，若实际短信需求重现需再对齐。
3. **音质/母带**：Hiro `webPlayback` 返回 master URL；`WrapperKeyClient/HlsVariants` 依赖 `EXT-X-MEDIA` 里的 BIT-DEPTH/SAMPLE-RATE 属性选择无损档。若真实 master 只在 GROUP-ID 里编码这些信息，`hires` 可能退化为 `lossless:0:0`，需真机核对。
4. **回退能力**：`CadencePlayback` 的整首落地回退与 `.m4p`/纯 AAC 无加密曲目路径已移除；后续若需要保留这些长尾场景，需补 Hiro 下载或明文 AAC 直链路径。
5. **依赖裁剪**：`app/cadence/backend` 已裁剪到 18 个保留文件（纯 Kotlin MIT 工具 + 解码包装/渲染器）；不再包含 Apple 原生包装、下载引擎、登录/目录/歌词等旧 Cadence 代码，`androidx.documentfile` 也已从依赖中移除。
6. **持久化**：只存设备 profile、store session、AMP tokens（Keystore AES-GCM）；不存密码/验证码。`autoLogin` 在冷启动只做本地恢复；服务端拒绝会在下一次 `manifestUrl/contentKey` 时清空引擎并报 `AUTH_EXPIRED`，界面需重启/重登才同步为未登录。

历史 Cadence Apple 引擎记录见 `docs/cadence-engine-integration.md`（已标记为被本文取代）。
