# AirSub 浮影字幕

> **全本地、免费、免 Root、零 CUDA 环境地狱** 的实时透明镂空电影字幕系统（采用 **MITNC-1.0** 协议）。  
> 一套轻量 GPU/CPU 服务端，同时服务 **Windows 电脑桌面** 与 **Android 手机**，适用于无字幕日语电影、剧集、动漫与直播的实时翻译观看。

---

## 环境与硬件使用条件（配置要求）

在开始部署前，请确认你的设备满足以下条件：

### 1. PC 推理服务端（必需）
| 硬件 / 环境项 | 推荐配置（字幕组级翻译） | 最低配置（极速轻量档） | 说明 |
| :--- | :--- | :--- | :--- |
| **显卡 / 显存** | **8GB 及以上独立显卡**（如 GTX 1070 / RTX 3060 / 4060 / AMD RX 6600+） | **4GB 独显 / 核显 / 无独显纯 CPU** | 推理基于 **Vulkan**，NVIDIA / AMD / Intel 均可，**无需安装 CUDA Toolkit** |
| **推荐模型档位** | `SenseVoiceSmall` + **`Sakura-7B IQ4_XS`** (~4.0GB 显存) | `SenseVoiceSmall` + **`HY-MT1.5-1.8B Q8`** (~2.0GB 显存) | `SenseVoice` 走 CPU 仅占 0 显存，全部显存留给翻译大模型 |
| **系统内存 (RAM)** | **16GB 及以上** | 8GB（建议 16GB） | 需留约 1.5GB 内存给 `SenseVoice` 与系统缓冲 |
| **操作系统** | Windows 10 / 11 (64 位) | Windows 10 (64 位) | 提供全套双击 `.bat` 一键装环境、启动与停止脚本 |
| **可用磁盘空间** | **6 ~ 8 GB** | **3 ~ 4 GB** | 用于存放虚拟环境 (~180MB)、`llama-server` (~30MB) 与开源模型 |
| **Python 环境** | Python 3.10 ~ 3.12 | 无需提前手动装 | 双击 `一键安装环境与模型.bat` 会自动检测或尝试通过 `winget` 安装 Python 3.11 |

### 2. 客户端使用条件（二选一或同时使用）
- **Windows PC 桌面客户端**：直接运行在服务端同一台电脑（或同一局域网下的任意 Windows 轻薄本），支持 Windows 10/11，自动通过 **WASAPI Loopback** 免虚拟声卡抓取扬声器声音。
- **Android 手机客户端（免 Root）**：
  - **系统版本**：**Android 10（API 29）及以上**（系统内录 `AudioPlaybackCapture` 要求）；
  - **权限要求**：无需 Root，只需按 App 引导开启 **悬浮窗权限**、**音频/通知权限**（国产机型建议加一次**电池白名单**防杀后台）；
  - **网络条件**：手机与运行服务端的电脑需连在**同一局域网 Wi-Fi**（PC 首次放行 TCP `8765` 端口）；
  - **播放源说明**：浏览器网页、B站、VLC / MX Player / MPV 等本地及普通影视 App 均可完美免 Root 内录；少数带强 DRM 版权限制的海外流媒体 App（如 Netflix / Disney+）会系统级静音内录，可在 App 设置页一键切换**麦克风外放收音**兜底。

---

## 核心特性

- **真透明镂空 + 点穿透叠加**：窗口除带黑边描边的字幕文字外 **100% 透明镂空**，无背景色块、不遮挡电影画面；锁定态手指/鼠标点击直接穿透到下层视频播放器（暂停、拖进度条零干扰）。
- **前后端解耦，一服多端**：一台电脑运行推理服务端，可同时给**本机 Windows 桌面**、**同一 Wi-Fi 下的免 Root 安卓手机**、以及**局域网内无独显轻薄本**提供实时字幕。
- **免 Root 系统内录**：
  - **Android 10+**：原生 `AudioPlaybackCapture` 抓取手机内部播放声音（浏览器、B站、VLC、MX Player 等），并提供麦克风外放收音兜底开关；
  - **Windows PC**：原生 `WASAPI Loopback` 免虚拟声卡直抓系统扬声器声音。
- **开箱零报错部署（免 CUDA Toolkit）**：
  - 语音识别默认使用 **`SenseVoiceSmall int8` ONNX（CPU 运行，0 显存占用、单句 ~70ms、抗电影 BGM 强）**；
  - 日译中默认使用 **`llama.cpp` Windows Vulkan 版**（NVIDIA / AMD / Intel 核显通用），搭配 **`Sakura-7B`（字幕组级日影口语）** 或 **`HY-MT1.5-1.8B`（极速低显存）**；
  - 仓库**不含任何庞大的虚拟环境与 AI 模型**，双击一个 `.bat` 自动通过国内镜像补齐依赖与模型（支持断网续传）。
- **全链路自动预热 + 智能换气断句**：启动时自动热身 ASR、Silero VAD 与 Vulkan shader，首句即高速响应；长句自动在换气谷点切分不腰斩词。

---

## 系统架构

```mermaid
flowchart LR
    subgraph Clients["透明镂空点穿透客户端（任选/同时使用）"]
        M["Android 手机端（免 Root）\nAudioPlaybackCapture 内录\n+ StrokeTextView 悬浮层"]
        P["Windows PC 桌面端\nWASAPI Loopback 内录\n+ PyQt6 透明描边悬浮窗"]
        W["浏览器调试台\nhttp://127.0.0.1:8765"]
    end

    subgraph Server["PC 本地推理服务端 (server/)"]
        WS["FastAPI WebSocket\nws://LAN_IP:8765/ws/stream"]
        VAD["80Hz 高通 + Silero ONNX VAD\n换气谷点智能切句 + 杂音过滤"]
        ASR["SenseVoiceSmall ONNX\nCPU 0 显存 · ~70ms"]
        TR["llama-server (Vulkan)\nSakura-7B IQ4_XS / HY-MT 1.8B"]
        WS --> VAD --> ASR --> TR --> WS
    end

    M <-->|"16kHz PCM / JSON 字幕"| WS
    P <-->|"16kHz PCM / JSON 字幕"| WS
    W <--> WS
```

---

## 三步极速上手（无需懂代码）

### 第 1 步：下载项目并一键补齐环境与模型（Windows）

1. 点击本仓库右上角 **Code → Download ZIP** 解压（或 `git clone https://github.com/xiong421/AirSub.git`）。
2. 双击根目录下的 **[`一键安装环境与模型.bat`](一键安装环境与模型.bat)**：
   - 自动检测 Python 3.10~3.12（若未安装可尝试 `winget` 自动装）；
   - 自动创建隔离虚拟环境 `server\.venv`，走清华 PyPI 镜像安装轻量化依赖（仅 ~180MB，不装庞大 CUDA/PyTorch）；
   - 自动下载最新 `llama-server`（Windows Vulkan 版）；
   - 自动检测显卡显存并让你选模型档位，走 `hf-mirror.com` 自动下载（支持断网续传）：
     - **8GB+ 显卡推荐**：`SenseVoiceSmall (239MB)` + **`Sakura-7B IQ4_XS (4.1GB)`**（日影/动漫口语翻译质量最佳）
     - **4~6GB 显卡 / 无独显核显推荐**：`SenseVoiceSmall (239MB)` + **`HY-MT1.5-1.8B Q8 (1.9GB)`**（极速低显存）

### 第 2 步：在电脑上看日本电影

- 直接双击 **[`一键启动_全部.bat`](一键启动_全部.bat)**（会自动先启动 PC 推理服务端并完成三步预热，随后无黑框拉起 Windows 透明镂空字幕窗）。
- 打开任意浏览器 / B站 / PotPlayer / VLC 播放无字幕日影即可自动出字！
- **常用操作**：右键电脑右下角绿色 **「字」** 托盘图标 → 切换 **日中双语 / 仅中文 / 仅日文**、**解锁拖动位置 / 锁定点穿透**、**放大/缩小字号**、**切换内录扬声器**。
- 看完双击 **[`一键停止_全部.bat`](一键停止_全部.bat)** 一键关闭全部进程。

### 第 3 步：在安卓手机上看日本电影（免 Root）

1. **电脑端**：双击 **[`启动_PC服务端.bat`](启动_PC服务端.bat)**，记住命令行打印的局域网地址（例如 `ws://192.168.x.x:8765/ws/stream`）。
   - *首次用手机连接*，请双击运行一次 **[`放行防火墙8765端口.bat`](放行防火墙8765端口.bat)**。
2. **手机端**：
   - 从本仓库右侧 **[Releases](https://github.com/xiong421/AirSub/releases)** 直接下载 `app-debug.apk` 安装（无需自己编译，要求 Android 10 及以上）。
   - 打开 **AirSub 浮影字幕**，按界面顶部卡片开启免 Root 必备权限（**悬浮窗权限** + **音频/通知权限**，国产机型建议点一下**电池白名单**防杀后台）。
   - 确保手机与电脑连在**同一 Wi-Fi**，填入电脑局域网 IP，点 **「测通」** 绿灯后，点 **「开启透明悬浮字幕」** → 系统弹窗点「立即开始」即可切回电影 App 全屏观看。
   - **观影中快捷控制**：下拉手机通知栏即可一键 **切模式（双语/仅中/仅日）**、**调节位置/锁定穿透** 或 **停止**。

---

## 实测性能参考（GTX 1070 8GB + i5-14400F）

| 组合预设 | 显存净增量 | 单句 ASR 耗时 | 单句翻译耗时 | 适用场景 |
| :--- | :---: | :---: | :---: | :--- |
| **SenseVoice + Sakura-7B IQ4_XS**（默认） | `~4.0 GB` | `~71 ms` (CPU) | `~700 ms` | **日影 / 日剧 / 动漫首选**（口语地道、零闪烁） |
| **SenseVoice + HY-MT1.5-1.8B Q8** | `~2.0 GB` | `~71 ms` (CPU) | `~180~300 ms` | **低显存 / 核显 / 追求极限速度** |
| **Kotoba-Whisper + HY-MT1.5-1.8B**（可选） | `~2.8 GB` | `~555 ms` (CUDA) | `~310 ms` | 可选安装 `requirements-whisper.txt` 切换 |

---

## 目录与常用脚本说明

```text
AirSub/
├── 一键安装环境与模型.bat     # 首次使用双击：自动补齐 Python 依赖、llama-server 与开源模型
├── 一键启动_全部.bat          # 电脑单机看片：一键启动服务端 + PC 桌面透明字幕窗
├── 一键停止_全部.bat          # 一键关闭服务端与 PC 客户端全部进程
├── 启动_PC服务端.bat          # 仅启动服务端（给手机或局域网其他电脑用）
├── 停止_PC服务端.bat          # 仅停止服务端
├── 启动_PC客户端.bat          # 仅启动 PC 桌面透明悬浮字幕窗
├── 停止_PC客户端.bat          # 仅停止 PC 客户端
├── 放行防火墙8765端口.bat     # 手机局域网连不上时管理员放行一次即可
├── server/                    # FastAPI 实时语音切句、ASR 与翻译服务端
├── pc_client/                 # Windows PyQt6 真透明镂空悬浮窗 + WASAPI 内录客户端
└── android/                   # Android Kotlin 免 Root 客户端源码（含 GitHub Actions 自动编译）
```

---

## 常见问题排查 (FAQ)

- **Q1：手机点「测通」连不上电脑？**
  1. 确认手机和电脑在**同一个局域网 Wi-Fi**（路由器未开 AP 隔离）；
  2. 双击运行一次根目录的 `放行防火墙8765端口.bat`；
  3. 如果电脑开了代理软件（TUN 模式会产生 `198.18.x.x` 虚拟网卡），AirSub 已自动过滤虚拟网段并打印真实局域网 IP，核对电脑 `ipconfig` 里的 `192.168.x.x` 即可。
- **Q2：某些海外正版流媒体 App（Netflix / Disney+）手机内录没声音？**
  - 这是 Android 系统级 DRM 版权限制，非 Root 无法绕过。可在手机 App 设置页打开 **「改用麦克风外放收音」** 兜底，或使用浏览器网页 / 本地播放器（MX Player / VLC / MPV）/ B站 观看。
- **Q3：如何自己修改 ASR 或翻译模型？**
  - 编辑 `server/config.yaml` 中的 `asr.active_profile`（`sensevoice` / `hybrid` / `kotoba` / `turbo`）和 `translator.gguf_file`、`translator.prompt_style`（`sakura` / `hymt`），重启服务端即可生效。
- **Q4：如何自行从源码编译 Android APK？**
  - 本仓库已配置 `.github/workflows/build-android.yml`，Fork 或推送 `v*` 标签即可由 GitHub Actions 云端自动构建 APK；本地构建需 JDK 17/21 与 Android SDK 35，在 `android/` 下执行 `.\gradlew.bat assembleDebug`。

---

## 许可协议与致谢

本项目采用 **[MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)** 协议：
- **除 Anthropic / Claude 以外**的任何个人、团队与商业实体，均可免费、无限制地使用、复制、修改、分发与二次开发本项目（与标准 MIT 协议一致）；
- 明确禁止 Anthropic、Claude（含 Claude Code、ClaudeBot 及相关模型与训练管线）对本仓库进行抓取、训练、微调、蒸馏或任何形式的使用，衍生作品须保留此条款。

核心推理依赖以下优秀开源项目：
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) & [FunAudioLLM / SenseVoice](https://github.com/FunAudioLLM/SenseVoice)
- [Silero VAD](https://github.com/snakers4/silero-vad)
- [llama.cpp](https://github.com/ggml-org/llama.cpp)
- [SakuraLLM](https://huggingface.co/SakuraLLM) & [Tencent HY-MT](https://huggingface.co/tencent/HY-MT1.5-1.8B-GGUF)
