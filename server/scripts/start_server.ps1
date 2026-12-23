param(
    [string]$TranslatorModel = "",
    [int]$TranslatorPort = 8081,
    [switch]$NoPreload
)

$ErrorActionPreference = "Stop"
$ServerDir = Split-Path -Parent $PSScriptRoot
Set-Location $ServerDir

if (-not $env:HF_ENDPOINT) {
    $env:HF_ENDPOINT = "https://hf-mirror.com"
}

$VenvPy = Join-Path $ServerDir ".venv\Scripts\python.exe"
if (-not (Test-Path $VenvPy)) {
    Write-Host "[初始化] 正在创建 Python 虚拟环境并安装依赖..." -ForegroundColor Cyan
    python -m venv --system-site-packages .venv
    & $VenvPy -m pip install --upgrade pip
    & $VenvPy -m pip install -r requirements.txt
}

# 如本机存在 llama-server 且 models\translator 下有 gguf 模型，自动拉起本地翻译服务
$LlamaExe = Get-Command llama-server -ErrorAction SilentlyContinue
if (-not $LlamaExe -and (Test-Path "$ServerDir\bin\llama-server.exe")) {
    $LlamaExe = Get-Item "$ServerDir\bin\llama-server.exe"
}

if (-not $TranslatorModel) {
    $gguf = Get-ChildItem "$ServerDir\models\translator\*.gguf" -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($gguf) { $TranslatorModel = $gguf.FullName }
}

$LlamaProc = $null
if ($LlamaExe -and $TranslatorModel -and (Test-Path $TranslatorModel)) {
    Write-Host "[翻译服务] 正在后台启动 llama-server (端口 $TranslatorPort): $TranslatorModel" -ForegroundColor Green
    $LlamaProc = Start-Process -FilePath $LlamaExe.FullName `
        -ArgumentList @("-m", $TranslatorModel, "--port", "$TranslatorPort", "--host", "127.0.0.1", "-ngl", "99", "-c", "2048", "-np", "2", "--alias", "local-ja-zh") `
        -PassThru -WindowStyle Minimized
    Start-Sleep -Seconds 2
} else {
    Write-Host "[提示] 未检测到本地 llama-server 或 GGUF 模型，将仅连接 config.yaml 中配置的翻译端点 (如 Ollama / 已有服务)。" -ForegroundColor Yellow
}

try {
    Write-Host "[字幕服务] 正在启动 FastAPI 实时字幕服务 (端口 8765)..." -ForegroundColor Cyan
    Write-Host "[防火墙提示] 若手机无法连接，请以管理员身份放行 TCP 8765 端口。" -ForegroundColor DarkGray
    $runArgs = @("run.py")
    if ($NoPreload) { $runArgs += "--no-preload" }
    & $VenvPy @runArgs
} finally {
    if ($LlamaProc -and -not $LlamaProc.HasExited) {
        Stop-Process -Id $LlamaProc.Id -Force -ErrorAction SilentlyContinue
    }
}
