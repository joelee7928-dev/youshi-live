# tv-single —— 优视直播单版通用包（mpv 原生播放器版）

本目录是 `YSPTV-v1.0.0-mpv.apk` 的完整源码：一个 Java（原生 WebView）+ C++/JNI 的 Android 工程，
外部 m3u 频道走 mpv 原生播放（`libmpv.so` + FFmpeg），内置央视频道走 WebView + hls.js。
包名 `com.youshi.app`，与仓库里 `app/`（本地源服务器版）、`tv-menu/`（电视版）同包名同签名，可互相覆盖安装。

## 目录结构

```
android/tv-single/
├── build.gradle / settings.gradle / gradle.properties   # Gradle 工程配置（AGP 8.13.0，compileSdk 36，targetSdk 34，minSdk 24）
├── gradle/wrapper/                                      # Gradle 8.14.3 wrapper
└── src/main/
    ├── AndroidManifest.xml
    ├── java/com/youshi/app/                             # Java 源码
    │   ├── MainActivity.java                            # 主界面、频道切换、源管理、测活、并发清理、播放内核分派
    │   ├── ChannelPanel.java                            # 设置 / 频道列表面板
    │   ├── IptvSource.java / EpgManager.java / Channel.java / Favorites.java
    │   ├── MpvPlayer.java / MpvPlayerView.java          # mpv Java 封装与 SurfaceView
    │   └── BootReceiver.java / CrashGuard.java / SwitchOverlay.java / Variant.java
    ├── cpp/                                             # JNI 桥（CMake 工程）
    │   ├── CMakeLists.txt
    │   ├── mpv_bridge.cpp                               # mpv_bridge JNI 实现（与 mpv-android 官方做法一致）
    │   └── include/                                     # mpv/client.h、libavcodec/jni.h 头文件
    ├── assets/
    │   ├── hls.min.js / player.html / inject.js         # WebView 播放与央视频页面注入脚本
    │   └── iptv.zip                                     # 内置预置直播源数据（不重复提交，见下文）
    ├── res/                                             # 图标、布局资源
    └── jniLibs/<abi>/                                   # 原生库（不提交到 Git，见下文获取方式）
```

## 原生库（`jniLibs`）说明

`src/main/jniLibs/<abi>/` 下的 `.so` 是**构建产物**，未提交到仓库（单套 ABI 约 110MB）。需要的库：

| 文件 | 来源 |
|---|---|
| `libmpv.so`、`libavcodec.so`、`libavformat.so`、`libavfilter.so`、`libavutil.so`、`libavdevice.so`、`libswresample.so`、`libswscale.so` | 仓库 workflow [`.github/workflows/build-libmpv.yml`](../../.github/workflows/build-libmpv.yml) 在 GitHub Actions 中从 mpv / FFmpeg 开源源码交叉编译，产出 artifact `libmpv-<abi>` |
| `libc++_shared.so` | Android NDK r30（`android-ndk-r30/toolchains/llvm/prebuilt/<host>/sysroot/usr/lib/<triple>/libc++_shared.so`）；用 NDK r27 的版本会缺少 libmpv 需要的 C++ 符号 |
| `libmpvbridge.so` | 由本工程 `src/main/cpp` 经 CMake 编译生成，无需手动放置 |

把上述两类 `.so` 放到 `src/main/jniLibs/<abi>/`，支持的 ABI：`arm64-v8a`、`armeabi-v7a`；模拟器测试另加 `x86_64`。
`libmpv.so` 是运行时加载的共享库，`libmpvbridge.so` 依赖它在运行时解析，不需要在 `CMakeLists.txt` 中链接 FFmpeg。

## 预置源数据（`assets/iptv.zip`）

`src/main/assets/iptv.zip`（约 42MB）与仓库里 `android/app/src/main/assets/iptv.zip` **内容完全一致**（SHA-256 `44139662632bad975d2ad1d2ac21e1363baf55be0fe16d7a6b0d166aabff9fa7`），为避免仓库重复存放同一个大文件，本目录未再提交该文件。构建前复制一份即可：

```bash
cp ../app/src/main/assets/iptv.zip src/main/assets/iptv.zip
```

## 构建

环境要求：

- JDK 17+（实测 JDK 21）
- Android SDK：platform `android-36`、build-tools `36.0.0`
- Android NDK `27.2.12479018`
- CMake `3.31.5`（Android SDK 的 cmake 包）
- Gradle 8.14.3（使用工程自带 wrapper）

```bash
cd android/tv-single
./gradlew assembleRelease                 # 正式包：arm64-v8a + armeabi-v7a
./gradlew assembleRelease -PincludeEmulatorAbi   # 额外包含 x86_64，用于模拟器回归测试
```

产物：`build/outputs/apk/release/tv-single-release-unsigned.apk`。

## 签名

发布密钥不在仓库中。使用自己的 keystore 完成对齐与签名，例如：

```bash
apksigner sign --ks <your-release.jks> --ks-key-alias <alias> \
  --ks-pass pass:<store-pass> --key-pass pass:<key-pass> \
  --out YSPTV-v1.0.0-mpv.apk build/outputs/apk/release/tv-single-release-unsigned.apk
```

如需保持与官方包互相覆盖安装，请使用与 `com.youshi.app` 官方包一致的签名证书。

## 关键实现说明

- **mpv 播放**：`MpvPlayerView` 持有 `SurfaceView`，在 `surfaceCreated` 后按 mpv-android 的顺序初始化 mpv、绑定 `wid`（Surface 指针），再 `loadfile`；`surfaceDestroyed` 置空 `wid`。`MpvPlayer` 捕获 `UnsatisfiedLinkError`，原生库缺失时自动降级 WebView。
- **JNI 符号**：`mpv_bridge.cpp` 的 JNI 函数名使用 `Java_com_youshi_app_MpvPlayer_00024MpvBridge_*`（`$` 转义为 5 位十六进制 `_00024`）。
- **源测活 / 并发清理**：`MainActivity.testUrlConnect` 8 秒超时判断 2xx；`cleanInvalidSource` 用固定线程池（最多 8 线程）+ `CountDownLatch` 并发测试外部源频道并移除失效项。
- **央视频 WebView**：伪装桌面 UA，`inject.js` 保留播放画面、隐藏浮层并回报状态；`player.html` 用 hls.js 播放内置源 m3u8。

## 开源许可

本工程使用 mpv（GPL-2.0+）与 FFmpeg（LGPL/GPL）共享库；重新分发时请遵守对应开源许可。
