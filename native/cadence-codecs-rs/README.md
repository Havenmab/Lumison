# cadence-codecs-rs

Pure-Rust Android JNI library (`libcadence-codecs.so`) exposing the `NativeAlac` and `NativeEac3`
codec entry points declared in `app/src/main/java/app/cadence/backend/engine/media/`.
It is independent of `libcadence-native.so` and links no Apple FairPlay/StoreServices binaries.

- `src/lib.rs` is adapted from the codec JNI bridge in `native/cadence-native-rs/src/lib.rs` of
  [`dstdoll/cadence`](https://github.com/dstdoll/cadence) at commit
  `63cdde0d682d86605dbe36b958a6d5481ca6af31` (MIT).
- `../cadence-alac` and `../cadence-eac3` are vendored copies of the same commit's crates;
  each directory carries its `LICENSE` and `UPSTREAM.md`.
- crates.io dependencies: `jni` 0.21.1 and `alac` 0.5.0 (pinned in `Cargo.lock`).

Build for arm64-v8a with the Android NDK from the repository root:

```sh
scripts/build-codecs-native.sh
```

This stages `app/src/main/jniLibs/arm64-v8a/libcadence-codecs.so` (git-ignored).
