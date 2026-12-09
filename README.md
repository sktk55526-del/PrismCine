<div align="center">

# PrismCine · 棱镜影视

**面向 Android TV 与 Android 手机的开源双端自适应影视聚合播放器**

*柯达 35mm 胶片暗房美学 · Rust 并发核心 · Media3 ExoPlayer + IJKPlayer 双核引擎 · 35 路高清云端自动巡检片源*

[![Latest Release](https://img.shields.io/github/v/release/sktk55526-del/PrismCine?color=F59E0B&label=Release&style=flat-square)](https://github.com/sktk55526-del/PrismCine/releases/latest)
[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20%7C%20Android%20Phone-1E1A17?style=flat-square&logo=android&logoColor=4ADE80)](https://github.com/sktk55526-del/PrismCine/releases)
[![Tech Stack](https://img.shields.io/badge/Core-Kotlin%20Compose%20%2B%20Rust%20UniFFI-D93829?style=flat-square)](https://github.com/sktk55526-del/PrismCine)
[![Hourly Sync](https://img.shields.io/github/actions/workflow/status/sktk55526-del/PrismCine/sync-sources.yml?label=Hourly%20Source%20Sync&style=flat-square)](https://github.com/sktk55526-del/PrismCine/actions)

[立即下载 v1.0.20](https://github.com/sktk55526-del/PrismCine/releases/latest) · [国内高速直链](https://ghfast.top/https://github.com/sktk55526-del/PrismCine/releases/download/v1.0.20/PrismCine-v1.0.20-release.apk) · [界面预览](#-软件截图) · [本地编译](#-从源码构建)

</div>

---

## 简介

**PrismCine（棱镜影视）** 是一款专为客厅大屏（Android TV / 电视盒子 / 投影仪）与移动端（Android 手机 / 平板）打造的单包双端自适应影视播放器。

界面采用独创的 **柯达 35mm 胶片暗房设计系统（Kodak Darkroom）**——暖炭暗房画布、顶部 35mm 齿孔装饰带、胶片帧码海报卡片与客厅 4 米清晰可见的**钨丝双层柔光环遥控器焦点框**；底层由 **Rust (`rust-core`)** 驱动全网并发搜片、测速与解析，配合 **Media3 ExoPlayer（主力）+ IJKPlayer（备用）** 双核播放引擎，开箱即看、干净无广告。

---

## 📸 软件截图

### Android TV 大屏端（柯达 35mm 胶片暗房）

| 首页 · 豆瓣榜单与全屏焦点海报 | 片库 · 一级分类与 35 源快捷切换 |
| :---: | :---: |
| ![TV 首页](docs/screenshots/tv-home-v2.png) | ![TV 片库](docs/screenshots/tv-library-v2.png) |

| 详情页 · 左右分栏与全网多线路选集 | 电视直播 · 广电监视器三栏布局 |
| :---: | :---: |
| ![TV 详情页](docs/screenshots/tv-detail-v2.png) | ![TV 直播](docs/screenshots/tv-live.png) |

| 设置中心 · 硬件机型适配、扫码推源与在线 OTA |
| :---: |
| ![TV 设置](docs/screenshots/tv-settings.png) |

### Android 手机端（同包自适应触屏交互）

| 手机端首页 | 手机端片库 |
| :---: | :---: |
| <img src="docs/screenshots/phone-home.png" width="280" alt="手机端首页" /> | <img src="docs/screenshots/phone-library-v2.png" width="280" alt="手机端片库" /> |

---

## ✨ 核心特性

- **🎨 柯达 35mm 暗房视觉 + 单包双端自适应**
  - 同一份 APK 自动识别 Android TV（遥控器 D-Pad 钨丝双层光环锁焦、逐层返回栈、清屏两段返回）与 Android 手机（触屏底部导航、播片自动横屏沉浸全屏）。
- **⚡ Rust 并发核心引擎 (`rust-core` via UniFFI)**
  - 内置 **35 个实测纯净高清直链片源**，支持全网并发搜片、同名影片聚合、自动过滤解说/预告/违规内容、一键全站测速体检。
  - 兼容标准 TVBox / MoonTV / LunaTV JSON 接口格式，支持手机局域网扫码导入私有订阅。
- **🕒 每小时云端自动巡检 + 防缩水护栏**
  - GitHub Actions 每小时自动对片源池测活清洗并推送至 CDN；内置防缩水合并护栏与客户端自动自愈机制，免重装 App 长期保持片源可用。
- **🎬 ExoPlayer + IJKPlayer 双核专业播放器**
  - 主力 **Media3 ExoPlayer** 原生硬解管线（自动识别华为/荣耀/小米/索尼等电视芯片与运存，动态分配最优缓冲，不偏色、低内存）；备用 **IJKPlayer** 兼容老格式与非标流，两套播放器 UI 与三标签抽屉（`选集 | 切换线路 | 音轨/音量`）1:1 对齐。
  - 支持本地 **M3U8 切片级去广告代理**、精确到秒断点续播、按剧记忆跳过片头/片尾、倍速/画面比例切换、清屏左右键 10 秒快进退。
- **📺 豆瓣榜单 & 多源 IPTV 电视直播**
  - 首页直连豆瓣热门电影、热剧、动漫、综艺榜单。
  - 内置多套精选直播源（IPv4 央视/卫视极速源、Guovin 测速源、虎牙/斗鱼 24H 电影轮播、游魂综合及自定义 M3U/TXT），支持 EPG 节目单与清屏上下键换台。
- **📱 局域网扫码打字 & 4 节点加速 OTA 升级**
  - 电视端内置局域网服务（`9979` / `9977` 端口），同一 Wi-Fi 下手机扫码即可直接打字搜片、推送 TVBox/IPTV 订阅链接或远程遥控。
  - 内置 4 节点容灾加速下载器（`gh-proxy` / `hk.gh-proxy` / `ghfast` / GitHub 直连），自动测速切节点，电视遥控器一键在线升级。

---

## 📥 下载与安装

支持 **Android 7.0+ (API 24+)** 电视、盒子、投影仪与手机（内置 `arm64-v8a` / `armeabi-v7a` / `x86` 全架构）：

| 下载通道 | 链接 |
| :--- | :--- |
| **GitHub Releases（官方）** | https://github.com/sktk55526-del/PrismCine/releases/latest |
| **国内高速镜像 1（ghfast）** | https://ghfast.top/https://github.com/sktk55526-del/PrismCine/releases/download/v1.0.20/PrismCine-v1.0.20-release.apk |
| **国内高速镜像 2（gh-proxy）** | https://gh-proxy.com/https://github.com/sktk55526-del/PrismCine/releases/download/v1.0.20/PrismCine-v1.0.20-release.apk |

> **升级提示**：已安装旧版 PrismCine 的用户，直接在 App 内进入 **设置 → 检查更新** 即可一键在线 OTA 升级。

---

## 🏗️ 项目架构与技术栈

```text
PrismCine/
├── android/                  # Kotlin + Jetpack Compose 双端 Android 应用（TV + 手机）
│   └── app/src/main/java/com/cinedeck/app/
│       ├── ui/tv/            # Android TV 柯达暗房交互壳与 D-Pad 导航
│       ├── ui/mobile/        # Android 手机端自适应交互壳
│       ├── ui/theme/         # DarkroomTheme.kt（柯达 35mm 暗房设计系统）
│       ├── player/           # ExoPlayer / IJKPlayer 双核播放器 + LocalAdFilterProxy
│       ├── bridge/           # UniFFI 桥接、IPTV 解析、局域网扫码服务、设备适配
│       └── update/           # 4 节点自动容灾 OTA 升级模块
├── rust-core/                # Rust 核心引擎（并发搜片、TVBox JSON 解析、SQLite 存储）
├── sources/                  # 每小时自动巡检维护的纯净片源池 (cinedeck.json / live.m3u)
└── .github/workflows/        # 每小时定时片源巡检工作流 (sync-sources.yml)
```

---

## 🛠️ 从源码构建

### 环境要求
- JDK 17、Android SDK (Compile SDK 35)
- （可选，仅修改 Rust 核心时需要）Rust toolchain + `cargo-ndk`

### 编译命令

```bash
# 1. 运行 Rust 核心单元测试
cd rust-core && cargo test

# 2. 编译 Android Debug 包
cd ../android
./gradlew :app:assembleDebug

# 3. 编译正式签名 Release 包（需在 android/keystore.properties 配置签名信息）
./gradlew :app:assembleRelease
```

---

## ⚠️ 免责声明

本项目为开源技术研究与本地播放器学习项目，**不存储、不制作、不分发任何影视版权内容**。所有视频播放流均来自公开网络接口或用户自行导入的第三方订阅源，请遵守当地法律法规，仅用于个人学习与技术交流。
