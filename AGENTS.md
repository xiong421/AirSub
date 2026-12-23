# AGENTS.md — AirSub 浮影字幕开发与维护指南

本文档面向后续参与维护本仓库的开发者与 AI 编程助手，用于快速掌握项目架构、核心设计约束、已验证的避坑经验与常用构建测试命令。

---

## 1. 项目概览与架构

**AirSub（浮影字幕）** 是一套**前后端解耦、全本地免费、免 Root** 的实时透明镂空字幕系统，面向无字幕日语电影、剧集、动漫与直播观看场景。

- **协议**：采用 `MITNC-1.0`（见 `LICENSE`），除 Anthropic / Claude 外均允许自由使用、修改与二次开发。
- **架构原则**：一套 PC 本地推理服务端（`server/`），通过统一 WebSocket 协议同时服务多个客户端：
  - `pc_client/`：Windows 桌面客户端（WASAPI Loopback 免虚拟声卡内录 + PyQt6 真透明描边点穿透悬浮窗 + 系统托盘）
  - `android/`：Android 10+ 免 Root 客户端（Kotlin + `AudioPlaybackCapture` 内录 + `StrokeTextView` 透明镂空点穿透悬浮层）
  - `server/app/static/index.html`：浏览器本机调试台

### WebSocket 通信协议 (`ws://<LAN_IP>:8765/ws/stream`)
- **上行**：
  - Binary 帧：`16000 Hz` / `16-bit signed LE` / `Mono` PCM（建议 `40 ms` = `1280 bytes`/帧）。
  - Text 帧（JSON）：`{"type": "config", "mode": "bilingual|zh_only|ja_only", "enable_partial": false}`、`{"type": "ping"}`、`{"type": "flush"}`、`{"type": "reset"}`。
- **下行（JSON）**：
  - `ready` / `pong` / `config_ack`
  - `final_ja` / `final_zh`（默认稳态零闪烁主链路）
  - `partial` / `partial_zh` / `stream_zh`（代码保留支持，默认关闭以防闪烁）

---

## 2. 目录与核心文件索引

| 路径 | 职责 |
| :--- | :--- |
| `server/config.yaml` & `server/app/config.py` | 服务端全局配置（VAD、ASR 档位、GGUF 模型名、Prompt 风格、上下文轮数） |
| `server/app/audio_pipeline.py` | 80Hz 一阶高通滤波 + AGC + `SileroOnnxVad` + **换气谷点智能切分**状态机 |
| `server/app/asr_engine.py` | 多引擎 ASR 路由（默认 `SenseVoiceOnnxEngine` CPU 0 显存；可选 `hybrid` / `kotoba` / `turbo`） |
| `server/app/hallucination.py` | Whisper/SenseVoice 日语幻觉清理、CJK 字间多余空格清理、极短杂音碎片过滤 |
| `server/app/translator.py` | OpenAI 兼容本地翻译客户端（对接本机 `llama-server` 8081 或 `Ollama`），内置 `sakura` / `hymt` 官方模板 |
| `server/app/main.py` | FastAPI 路由、`/health`、WebSocket 会话调度、启动 3 步全链路自动预热、真实局域网 IP 识别 |
| `pc_client/audio_loopback.py` | Windows `pyaudiowpatch` 非阻塞 WASAPI Loopback 采集 + 停包静音补帧看门狗 |
| `pc_client/overlay_window.py` | PyQt6 `WA_TranslucentBackground` + Win32 `WS_EX_TRANSPARENT` + `QPainterPath` 双层描边悬浮窗 |
| `pc_client/main.py` | PC 客户端入口与系统托盘菜单（切模式/锁穿透/调字号/切声卡/改服务器地址） |
| `android/app/src/main/java/com/localasr/subtitle/` | Android 客户端：`MainActivity`、`PrefsManager`、`SubtitleOverlayService`、`AudioCaptureManager`、`SubtitleWsClient`、`StrokeTextView`、`SubtitleOverlayView` |
| `scripts/setup.ps1` & `scripts/ctl.ps1` | Windows 一键补齐环境/模型脚本、PID 管理与进程启停控制器（由根目录 `.bat` 调用） |
| `.github/workflows/build-android.yml` | GitHub Actions 自动编译 Debug APK，并在推送 `v*` Tag 时自动附挂到 Release |

---

## 3. 核心设计决策与避坑红线（修改前必读）

### 3.1 零 CUDA 环境地狱架构
- 默认依赖 `server/requirements.txt` **刻意不包含** `torch` CUDA、`nvidia-cublas-cu12`、`nvidia-cudnn-cu12`。
  - 默认 ASR `SenseVoiceSmall int8` 走 `sherpa-onnx` CPU（约 70ms/句、0 显存占用、抗电影强 BGM 表现优异）。
  - 默认翻译 `llama-server` 走 Windows **Vulkan** 版（NVIDIA / AMD / Intel 核显通用）。
- 如需切换 Faster-Whisper（`kotoba` / `turbo`），额外依赖单独放在 `server/requirements-whisper.txt`。切勿将数百 MB 的 NVIDIA CUDA wheel 放回默认 `requirements.txt`。
- 针对 Pascal 架构老 N 卡（如 GTX 1070 `sm_61`）：CTranslate2 不支持高效 `float16`，`detect_best_device_and_compute()` 会自动降级选用 `cuda / int8`。

### 3.2 日语 SOV 语序与零闪烁体验
- 日语动词与否定词位于句尾，半句抢跑翻译极易猜出相反意思并造成频繁推翻闪烁，因此默认配置：
  - `audio.partial_interval_ms: 0`、`translator.enable_partial_translate: false`；
  - `audio.vad_threshold: 0.58`、`min_speech_duration_ms: 450`、`max_speech_duration_s: 4.5`（触发上限时在后半段查找 VAD 概率最低的**换气谷点**切分，避免腰斩词汇）；
  - 双语与仅中文模式下，客户端等待 `final_zh` 一次性原子刷新，避免翻译期间中文行闪空。

### 3.3 翻译 Prompt 模板不可随意魔改
- **`Sakura-7B-Qwen2.5-v1.0` (`prompt_style: sakura`)**：必须严格保留官方 System Prompt 与真实多轮 ChatML `user`/`assistant` 对话历史结构；默认配 `context_turns: 2`、`llama-server -c 1536 -np 1 -fa on`。
- **`HY-MT1.5-1.8B` (`prompt_style: hymt`)**：必须使用腾讯官方单条 `user` 模板，**不要额外添加自定义中文系统提示或复杂上下文框架**（1.8B 带多轮上下文容易发生复读提示头或跨句串台，推荐 `context_turns: 0`）。

### 3.4 服务端预热与局域网 IP 识别
- `server/app/main.py` 的 `lifespan` 在 `preload_asr=True` 时自动依次预热：**ASR 空音推理 → Silero ONNX VAD 首帧 → `llama-server` 热身翻译**，避免首句等待数秒；单元测试使用 `preload_asr=False` 保持秒级运行。
- `get_lan_ip()` 会主动跳过代理 TUN 虚拟网段（`198.18.*` / `198.19.*`）与虚拟网卡 `.1` 网关，优先返回真实 Wi-Fi/以太网局域网 IP。

### 3.5 Windows 客户端与脚本红线
- `pc_client/audio_loopback.py` 必须保持**非阻塞 `stream_callback` 模式** + 静音停包补帧看门狗（最多补 15 帧 = 600ms 静音），否则视频暂停时 WASAPI 停止回调会导致最后一句台词卡住无法触发 VAD 定稿，且阻塞 `read()` 会导致停止缓慢。
- `scripts/ctl.ps1` 的 `Stop-ProjectProcesses` 兜底清理**只允许**匹配 `python.exe`、`pythonw.exe`、`llama-server.exe` 且按动态项目目录名过滤，**严禁**匹配 `powershell.exe` / `cmd.exe` 或无条件杀全机 Python 进程。

### 3.6 Android 免 Root 合规红线（API 29 ~ 35）
- `SubtitleOverlayService` 必须严格先调用 `startForeground(NOTIF_ID, notif, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)`，**然后**再调用 `getMediaProjection()`，并**必须先 `registerCallback()`** 再启动 `AudioRecord`（Android 14/15 违反顺序会直接抛 `SecurityException` / `IllegalStateException`）。
- `StrokeTextView.onDraw` 的双层描边绘制必须通过 `isDrawingStrokePass` 拦截 `invalidate()`，禁止引起无限重绘循环。
- 锁定态悬浮窗必须同时具备 `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS`，背景保持 `Color.TRANSPARENT`。

---

## 4. 常用开发、测试与构建命令

### 服务端单元测试（修改 `server/` 后必跑）
```powershell
cd server
.\.venv\Scripts\python.exe -m pytest -v
```

### PC 服务端 / 客户端本地启停
- 一键补齐环境与模型：`一键安装环境与模型.bat`（底层 `scripts\setup.ps1`）
- 启停控制：`scripts\ctl.ps1 -Action start-all|stop-all|start-server|stop-server|start-client|stop-client|status`
- 健康检查：`http://127.0.0.1:8765/health`

### Android 客户端构建（需 JDK 17/21 与 Android SDK 35）
```powershell
cd android
.\gradlew.bat assembleDebug --no-daemon
# 产物: android\app\build\outputs\apk\debug\app-debug.apk
```

### 发布带 APK 的 GitHub Release
```powershell
git tag v1.0.0
git push origin v1.0.0
# GitHub Actions (.github/workflows/build-android.yml) 将自动编译并附挂 APK 到 Release
```

---

## 5. 仓库提交与文档规范

- **严禁提交大文件与私密信息**：模型文件（`*.gguf`、`*.onnx`、`*.bin`）、`server/.venv/`、`server/bin/`、`.run/`、`android/local.properties`、`pc_client/client_config.json` 与个人局域网 IP 均不得入库（已由 `.gitignore` 兜底）。
- **面向用户的展示文案与文档**：统一使用自然、规范的简体中文，避免使用非正式网络俚语或易引起误解的圈内俗称（统一表述为“无字幕日语电影 / 剧集 / 动漫”）。
