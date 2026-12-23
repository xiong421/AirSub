# AirSub 浮影字幕 — 小白零门槛一键补齐环境、运行时与开源模型脚本
param(
    [ValidateSet("auto", "sakura-7b", "hymt-1.8b")]
    [string]$ModelPreset = "auto",
    [string]$PipIndex = "https://pypi.tuna.tsinghua.edu.cn/simple",
    [string]$HfMirror = "https://hf-mirror.com"
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$RootDir = Split-Path -Parent $PSScriptRoot
$ServerDir = Join-Path $RootDir "server"
$VenvDir = Join-Path $ServerDir ".venv"
$VenvPy = Join-Path $VenvDir "Scripts\python.exe"

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  AirSub 浮影字幕 · 一键环境补齐与模型下载向导" -ForegroundColor Cyan
Write-Host "  (无需 CUDA Toolkit，自动走国内镜像，支持断网续传)" -ForegroundColor DarkGray
Write-Host "============================================================" -ForegroundColor Cyan

# 1. 检测显卡显存，自动推荐最合适模型档位
$vramMb = 0
$gpuName = "未知显卡 / 核显"
$nv = Get-Command nvidia-smi -ErrorAction SilentlyContinue
if ($nv) {
    try {
        $line = (nvidia-smi --query-gpu=name,memory.total --format=csv,noheader,nounits 2>$null | Select-Object -First 1)
        if ($line) {
            $parts = $line.Split(",")
            $gpuName = $parts[0].Trim()
            $vramMb = [int]$parts[1].Trim()
        }
    } catch {}
}
Write-Host "[硬件检测] 显卡: $gpuName (显存: ${vramMb} MiB)" -ForegroundColor Green

if ($ModelPreset -eq "auto") {
    Write-Host ""
    Write-Host "请选择要下载的本地日译中模型档位：" -ForegroundColor Yellow
    if ($vramMb -ge 7500) {
        Write-Host "  [1] Sakura-7B (IQ4_XS, ~4.1GB) — 字幕组级日影/动漫口语翻译（推荐，你的 8GB+ 显卡可流畅运行）"
        Write-Host "  [2] HY-MT1.5-1.8B (Q8_0, ~1.9GB) — 极速轻量，低显存/无独显电脑适用"
        $choice = Read-Host "请输入 1 或 2（直接回车默认选 1）"
        $ModelPreset = if ($choice -eq "2") { "hymt-1.8b" } else { "sakura-7b" }
    } else {
        Write-Host "  [1] HY-MT1.5-1.8B (Q8_0, ~1.9GB) — 极速轻量（推荐，适配 4~6GB 显卡或核显/CPU）"
        Write-Host "  [2] Sakura-7B (IQ4_XS, ~4.1GB) — 字幕组级翻译（需要 8GB+ 显存或 16GB 内存）"
        $choice = Read-Host "请输入 1 或 2（直接回车默认选 1）"
        $ModelPreset = if ($choice -eq "2") { "sakura-7b" } else { "hymt-1.8b" }
    }
}

# 2. 检查或自动安装 Python 3.10~3.12
function Find-SuitablePython {
    foreach ($candidate in @("python", "python3", "py")) {
        $cmd = Get-Command $candidate -ErrorAction SilentlyContinue
        if (-not $cmd) { continue }
        try {
            $argsVer = if ($candidate -eq "py") { @("-3.11", "-c", "import sys; print(sys.version_info.major, sys.version_info.minor, sys.executable)") } else { @("-c", "import sys; print(sys.version_info.major, sys.version_info.minor, sys.executable)") }
            $out = & $candidate @argsVer 2>$null
            if ($out) {
                $toks = $out.Trim().Split(" ", 3)
                $maj = [int]$toks[0]; $min = [int]$toks[1]; $exe = $toks[2]
                if ($maj -eq 3 -and $min -ge 10 -and $min -le 12) {
                    return $exe
                }
            }
        } catch {}
    }
    return $null
}

$basePy = Find-SuitablePython
if (-not $basePy) {
    Write-Host "[依赖检查] 未检测到 Python 3.10~3.12，尝试使用 winget 自动安装 Python 3.11..." -ForegroundColor Yellow
    $wg = Get-Command winget -ErrorAction SilentlyContinue
    if ($wg) {
        winget install -e --id Python.Python.3.11 --accept-package-agreements --accept-source-agreements
        $env:PATH = "$env:LOCALAPPDATA\Programs\Python\Python311;$env:LOCALAPPDATA\Programs\Python\Python311\Scripts;" + $env:PATH
        $basePy = Find-SuitablePython
    }
    if (-not $basePy) {
        Write-Host "[错误] 未能自动找到 Python 3.11。请前往 https://www.python.org/downloads/release/python-3119/ 安装 Python 3.11（勾选 Add python.exe to PATH），然后重新双击本脚本。" -ForegroundColor Red
        exit 1
    }
}
Write-Host "[1/4] 检测到可用 Python: $basePy" -ForegroundColor Green

# 3. 创建隔离虚拟环境并安装轻量化依赖
if (-not (Test-Path $VenvPy)) {
    Write-Host "[2/4] 正在创建独立虚拟环境 server\.venv ..." -ForegroundColor Cyan
    & $basePy -m venv $VenvDir
}
Write-Host "[2/4] 正在安装轻量化依赖（清华 PyPI 镜像，约 180MB）..." -ForegroundColor Cyan
& $VenvPy -m pip install -q --upgrade pip -i $PipIndex
& $VenvPy -m pip install -r (Join-Path $ServerDir "requirements.txt") -i $PipIndex

# 4. 自动下载 llama-server (Windows Vulkan，适配 NVIDIA / AMD / Intel 核显)
Write-Host "[3/4] 正在部署本地推理引擎 llama-server (Vulkan)..." -ForegroundColor Cyan
& $VenvPy (Join-Path $ServerDir "scripts\download_llama_server.py")

# 5. 自动下载 SenseVoiceSmall ONNX + 选定的日译中 GGUF 模型
Write-Host "[4/4] 正在下载语音识别与日译中模型 (镜像: $HfMirror)..." -ForegroundColor Cyan
$env:HF_ENDPOINT = $HfMirror
& $VenvPy (Join-Path $ServerDir "scripts\download_models.py") --asr sensevoice --translator $ModelPreset --mirror $HfMirror

# 同步写入 config.yaml 中对应的模型文件名与提示词风格
$cfgPath = Join-Path $ServerDir "config.yaml"
if (Test-Path $cfgPath) {
    $cfgText = Get-Content $cfgPath -Raw -Encoding UTF8
    if ($ModelPreset -eq "hymt-1.8b") {
        $cfgText = $cfgText -replace 'gguf_file:\s*"[^"]+"', 'gguf_file: "HY-MT1.5-1.8B-Q8_0.gguf"'
        $cfgText = $cfgText -replace 'prompt_style:\s*"[^"]+"', 'prompt_style: "hymt"'
        $cfgText = $cfgText -replace 'context_turns:\s*\d+', 'context_turns: 0'
    } else {
        $cfgText = $cfgText -replace 'gguf_file:\s*"[^"]+"', 'gguf_file: "sakura-7b-qwen2.5-v1.0-iq4xs.gguf"'
        $cfgText = $cfgText -replace 'prompt_style:\s*"[^"]+"', 'prompt_style: "sakura"'
        $cfgText = $cfgText -replace 'context_turns:\s*\d+', 'context_turns: 2'
    }
    Set-Content -Path $cfgPath -Value $cfgText -Encoding UTF8 -NoNewline
}

Write-Host ""
Write-Host "============================================================" -ForegroundColor Green
Write-Host "  AirSub 浮影字幕 环境与模型全部补齐完成！" -ForegroundColor Green
Write-Host "  - 电脑看电影：直接双击「一键启动_全部.bat」" -ForegroundColor Green
Write-Host "  - 手机看电影：双击「启动_PC服务端.bat」，手机装 Release APK 连同一 Wi-Fi" -ForegroundColor Green
Write-Host "  - 如手机测通失败：请右键管理员运行一次「放行防火墙8765端口.bat」" -ForegroundColor DarkGray
Write-Host "============================================================" -ForegroundColor Green
