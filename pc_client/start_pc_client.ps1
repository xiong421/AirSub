param(
    [string]$ServerUrl = "ws://127.0.0.1:8765/ws/stream",
    [string]$Mode = "bilingual"
)

$ErrorActionPreference = "Stop"
$ClientDir = $PSScriptRoot
$RootDir = Split-Path -Parent $ClientDir
$VenvPy = Join-Path $RootDir "server\.venv\Scripts\python.exe"

if (-not (Test-Path $VenvPy)) {
    Write-Host "未找到共享 Python 虚拟环境，请先运行 server\scripts\start_server.ps1 或安装依赖。" -ForegroundColor Red
    exit 1
}

Set-Location $ClientDir
Write-Host "[PC透明字幕] 正在启动 Windows 桌面透明镂空点穿透字幕客户端..." -ForegroundColor Cyan
Write-Host "             右键右下角绿色「字」托盘图标可切换双语/解锁拖动位置/退出。" -ForegroundColor DarkGray
& $VenvPy main.py --server $ServerUrl --mode $Mode
