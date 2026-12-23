# Environment & Hardware Checker for Local Japanese Movie Live Subtitle Server
$ErrorActionPreference = "Continue"

Write-Host "=== 1. GPU / VRAM ===" -ForegroundColor Cyan
$nvidiaSmi = Get-Command nvidia-smi -ErrorAction SilentlyContinue
if ($nvidiaSmi) {
    nvidia-smi --query-gpu=name,memory.total,memory.free,driver_version --format=csv
} else {
    Write-Host "nvidia-smi not found." -ForegroundColor Yellow
    Get-CimInstance Win32_VideoController | Select-Object Name, AdapterRAM | Format-Table -AutoSize
}

Write-Host "=== 2. CPU & RAM ===" -ForegroundColor Cyan
$cpu = (Get-CimInstance Win32_Processor | Select-Object -First 1).Name
$ramGb = [math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory / 1GB, 1)
Write-Host "CPU: $cpu"
Write-Host "RAM: ${ramGb} GB"

Write-Host "=== 3. Python & Local LLM Runtimes ===" -ForegroundColor Cyan
foreach ($cmd in @("python", "py", "uv", "conda", "pip", "ollama", "llama-server", "ffmpeg")) {
    $c = Get-Command $cmd -ErrorAction SilentlyContinue
    if ($c) {
        Write-Host ("{0,-14}: {1}" -f $cmd, $c.Source)
    } else {
        Write-Host ("{0,-14}: [not found]" -f $cmd) -ForegroundColor DarkGray
    }
}

if (Get-Command python -ErrorAction SilentlyContinue) {
    Write-Host "--- Python Version & Torch/CUDA ---"
    python --version
    python -c "import sys; print('exe:', sys.executable)" 2>$null
    python -c "import torch; print('torch:', torch.__version__, 'cuda:', torch.cuda.is_available(), 'device:', torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'none')" 2>$null
    python -c "import faster_whisper; print('faster_whisper:', faster_whisper.__version__)" 2>$null
    python -c "import llama_cpp; print('llama_cpp:', llama_cpp.__version__)" 2>$null
}

Write-Host "=== 4. Android Build Toolchain ===" -ForegroundColor Cyan
foreach ($cmd in @("java", "javac", "gradle", "adb")) {
    $c = Get-Command $cmd -ErrorAction SilentlyContinue
    if ($c) {
        Write-Host ("{0,-14}: {1}" -f $cmd, $c.Source)
    } else {
        Write-Host ("{0,-14}: [not found]" -f $cmd) -ForegroundColor DarkGray
    }
}
Write-Host "JAVA_HOME       : $env:JAVA_HOME"
Write-Host "ANDROID_HOME    : $env:ANDROID_HOME"
Write-Host "ANDROID_SDK_ROOT: $env:ANDROID_SDK_ROOT"

$commonSdkPaths = @(
    "$env:LOCALAPPDATA\Android\Sdk",
    "C:\Android\Sdk",
    "D:\Android\Sdk",
    "D:\Sdk"
)
foreach ($p in $commonSdkPaths) {
    if (Test-Path $p) {
        Write-Host "Found Android SDK candidate: $p" -ForegroundColor Green
    }
}

Write-Host "=== 5. LAN IPv4 Addresses ===" -ForegroundColor Cyan
Get-NetIPAddress -AddressFamily IPv4 | Where-Object {
    $_.IPAddress -notlike "127.*" -and $_.IPAddress -notlike "169.254.*"
} | Select-Object InterfaceAlias, IPAddress | Format-Table -AutoSize
