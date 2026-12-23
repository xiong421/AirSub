param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("start-server", "stop-server", "start-client", "stop-client", "start-all", "stop-all", "status")]
    [string]$Action,
    [string]$ServerUrl = "ws://127.0.0.1:8765/ws/stream",
    [switch]$NoPreload
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$RootDir = Split-Path -Parent $PSScriptRoot
$ServerDir = Join-Path $RootDir "server"
$ClientDir = Join-Path $RootDir "pc_client"
$RunDir = Join-Path $RootDir ".run"
New-Item -ItemType Directory -Path $RunDir -Force | Out-Null

$VenvPy = Join-Path $ServerDir ".venv\Scripts\python.exe"
$VenvPyw = Join-Path $ServerDir ".venv\Scripts\pythonw.exe"
if (-not (Test-Path $VenvPy)) {
    Write-Host "[错误] 未找到虚拟环境: $VenvPy" -ForegroundColor Red
    exit 1
}

$PidLlama = Join-Path $RunDir "llama_server.pid"
$PidAsr = Join-Path $RunDir "asr_server.pid"
$PidClient = Join-Path $RunDir "pc_client.pid"

function Test-PidAlive([string]$PidFile) {
    if (-not (Test-Path $PidFile)) { return $null }
    $raw = (Get-Content $PidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    if (-not $raw) { return $null }
    $procId = 0
    if (-not [int]::TryParse($raw.Trim(), [ref]$procId)) { return $null }
    $p = Get-Process -Id $procId -ErrorAction SilentlyContinue
    if ($p) { return $procId }
    Remove-Item $PidFile -Force -ErrorAction SilentlyContinue
    return $null
}

function Stop-ProjectProcesses([string]$Kind) {
    $stopped = 0
    $pidFiles = @()
    $patterns = @()

    $rootName = Split-Path -Leaf $RootDir
    if ($Kind -eq "server") {
        $pidFiles = @($PidAsr, $PidLlama)
        $patterns = @(
            "*$rootName*server*run.py*",
            "*$rootName*server*bin*llama-server*"
        )
    } elseif ($Kind -eq "client") {
        $pidFiles = @($PidClient)
        $patterns = @(
            "*$rootName*pc_client*main.py*"
        )
    }

    foreach ($pf in $pidFiles) {
        $procId = Test-PidAlive $pf
        if ($procId) {
            try {
                Stop-Process -Id $procId -Force -ErrorAction Stop
                $stopped++
                Write-Host "  已停止 PID $procId ($(Split-Path -Leaf $pf))" -ForegroundColor Yellow
            } catch {}
        }
        Remove-Item $pf -Force -ErrorAction SilentlyContinue
    }

    # 兜底按完整命令行精确匹配，仅清理本项目 python/llama-server 进程，绝不误杀 powershell/cmd 或其他程序
    $allowedNames = @("python.exe", "pythonw.exe", "llama-server.exe")
    $allProcs = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
        $_.CommandLine -and ($allowedNames -contains $_.Name.ToLower()) -and ($_.ProcessId -ne $PID)
    }
    foreach ($proc in $allProcs) {
        $cmd = $proc.CommandLine
        $matched = $false
        foreach ($pat in $patterns) {
            if ($cmd -like $pat) {
                $matched = $true
                break
            }
        }
        if ($matched) {
            try {
                Stop-Process -Id $proc.ProcessId -Force -ErrorAction Stop
                $stopped++
                Write-Host "  已清理残留进程 PID $($proc.ProcessId) ($($proc.Name))" -ForegroundColor Yellow
            } catch {}
        }
    }

    if ($stopped -eq 0) {
        Write-Host "  当前没有运行中的 $Kind 进程。" -ForegroundColor DarkGray
    } else {
        Write-Host "  完成：共停止 $stopped 个进程。" -ForegroundColor Green
    }
}

function Start-Server {
    $aliveAsr = Test-PidAlive $PidAsr
    if ($aliveAsr) {
        Write-Host "[提示] PC 服务端已在运行中 (PID: $aliveAsr)，如需重启请先运行停止脚本。" -ForegroundColor Yellow
        return
    }

    $env:HF_ENDPOINT = if ($env:HF_ENDPOINT) { $env:HF_ENDPOINT } else { "https://hf-mirror.com" }

    # 1. 启动本地 llama-server (Vulkan 翻译引擎，优先加载 config.yaml 指定的 gguf_file)
    $aliveLlama = Test-PidAlive $PidLlama
    $llamaExe = Join-Path $ServerDir "bin\llama-server.exe"
    $trDir = Join-Path $ServerDir "models\translator"
    $gguf = $null
    $cfgYaml = Join-Path $ServerDir "config.yaml"
    if (Test-Path $cfgYaml) {
        $m = Select-String -Path $cfgYaml -Pattern '^\s*gguf_file:\s*"?([^"#\r\n]+)"?' | Select-Object -First 1
        if ($m) {
            $cand = Join-Path $trDir $m.Matches[0].Groups[1].Value.Trim()
            if (Test-Path $cand) { $gguf = Get-Item $cand }
        }
    }
    if (-not $gguf) {
        $gguf = Get-ChildItem (Join-Path $trDir "*sakura*7b*.gguf") -ErrorAction SilentlyContinue | Select-Object -First 1
    }
    if (-not $gguf) {
        $gguf = Get-ChildItem (Join-Path $trDir "*.gguf") -ErrorAction SilentlyContinue | Select-Object -First 1
    }
    if (-not $aliveLlama -and (Test-Path $llamaExe) -and $gguf) {
        $llamaLog = Join-Path $RunDir "llama_server.log"
        # 1.8B 小模型开 -np 2 双并发，7B 大模型开 -np 1 省显存
        $npSlots = if ($gguf.Name -match "7b|7B") { "1" } else { "2" }
        Write-Host "[1/2] 启动本地日译中服务 llama-server ($($gguf.Name), slots=$npSlots)..." -ForegroundColor Cyan
        $lp = Start-Process -FilePath $llamaExe `
            -ArgumentList @("-m", $gguf.FullName, "--host", "127.0.0.1", "--port", "8081", "-ngl", "99", "-c", "1536", "-np", $npSlots, "-fa", "on", "--alias", "local-ja-zh") `
            -WorkingDirectory $ServerDir `
            -RedirectStandardOutput $llamaLog `
            -RedirectStandardError (Join-Path $RunDir "llama_server.err.log") `
            -WindowStyle Hidden `
            -PassThru
        Set-Content -Path $PidLlama -Value $lp.Id -Encoding ASCII
    } elseif ($aliveLlama) {
        Write-Host "[1/2] llama-server 已在运行 (PID: $aliveLlama)。" -ForegroundColor DarkGray
    } else {
        Write-Host "[1/2] 未发现 llama-server 或 GGUF 模型，将仅连接 config.yaml 配置的翻译服务。" -ForegroundColor Yellow
    }

    # 2. 启动 FastAPI 实时 ASR 服务端（独立日志窗口，方便查看二维码与实时延迟）
    Write-Host "[2/2] 启动 PC 实时 ASR 字幕服务端 (端口 8765)..." -ForegroundColor Cyan
    $runPy = Join-Path $ServerDir "run.py"
    $asrArgs = @($runPy)
    if ($NoPreload) { $asrArgs += "--no-preload" }

    $ap = Start-Process -FilePath $VenvPy `
        -ArgumentList $asrArgs `
        -WorkingDirectory $ServerDir `
        -WindowStyle Normal `
        -PassThru
    Set-Content -Path $PidAsr -Value $ap.Id -Encoding ASCII

    # 等待 /health 就绪
    Write-Host "  正在等待 8765 端口就绪（首次加载 CUDA 模型约需 4~8 秒）..." -ForegroundColor DarkGray
    $ready = $false
    for ($i = 0; $i -lt 45; $i++) {
        Start-Sleep -Seconds 1
        if (-not (Get-Process -Id $ap.Id -ErrorAction SilentlyContinue)) {
            Write-Host "[错误] 服务端进程提前退出，请查看弹出窗口中的报错信息。" -ForegroundColor Red
            Remove-Item $PidAsr -Force -ErrorAction SilentlyContinue
            exit 1
        }
        try {
            $resp = Invoke-RestMethod -Uri "http://127.0.0.1:8765/health" -TimeoutSec 2
            if ($resp.status -eq "ok") {
                $ready = $true
                Write-Host "[就绪] PC 服务端启动成功！" -ForegroundColor Green
                Write-Host "       调试网页: http://127.0.0.1:8765/" -ForegroundColor Green
                Write-Host "       手机地址: $($resp.ws_url)" -ForegroundColor Green
                break
            }
        } catch {}
    }
    if (-not $ready) {
        Write-Host "[提示] 服务端仍在后台加载模型中，稍等片刻即可连接。" -ForegroundColor Yellow
    }
}

function Start-Client {
    $aliveCli = Test-PidAlive $PidClient
    if ($aliveCli) {
        Write-Host "[提示] PC 透明字幕客户端已在运行中 (PID: $aliveCli)，请看右下角系统托盘绿色「字」图标。" -ForegroundColor Yellow
        return
    }

    $mainPy = Join-Path $ClientDir "main.py"
    $pyExe = if (Test-Path $VenvPyw) { $VenvPyw } else { $VenvPy }
    Write-Host "[启动] 正在启动 Windows PC 透明镂空点穿透字幕客户端 ($ServerUrl)..." -ForegroundColor Cyan

    $cp = Start-Process -FilePath $pyExe `
        -ArgumentList @($mainPy, "--server", $ServerUrl) `
        -WorkingDirectory $ClientDir `
        -PassThru
    Set-Content -Path $PidClient -Value $cp.Id -Encoding ASCII

    Start-Sleep -Milliseconds 900
    if (Get-Process -Id $cp.Id -ErrorAction SilentlyContinue) {
        Write-Host "[就绪] PC 桌面透明字幕已启动 (PID: $($cp.Id))！" -ForegroundColor Green
        Write-Host "       右键右下角绿色「字」托盘图标可切双语/解锁拖动位置/退出。" -ForegroundColor Green
    } else {
        Write-Host "[错误] PC 客户端启动失败，请直接用 python pc_client\main.py 查看报错。" -ForegroundColor Red
        Remove-Item $PidClient -Force -ErrorAction SilentlyContinue
        exit 1
    }
}

function Show-Status {
    $pLlama = Test-PidAlive $PidLlama
    $pAsr = Test-PidAlive $PidAsr
    $pCli = Test-PidAlive $PidClient
    Write-Host "=== 当前运行状态 ===" -ForegroundColor Cyan
    Write-Host ("  llama-server (8081) : {0}" -f ($(if ($pLlama) { "运行中 (PID $pLlama)" } else { "未运行" })))
    Write-Host ("  ASR 服务端   (8765) : {0}" -f ($(if ($pAsr) { "运行中 (PID $pAsr)" } else { "未运行" })))
    Write-Host ("  PC 透明字幕客户端   : {0}" -f ($(if ($pCli) { "运行中 (PID $pCli)" } else { "未运行" })))
}

switch ($Action) {
    "start-server" { Start-Server }
    "stop-server"  { Write-Host "[停止] 正在停止 PC 推理服务端..." -ForegroundColor Cyan; Stop-ProjectProcesses "server" }
    "start-client" { Start-Client }
    "stop-client"  { Write-Host "[停止] 正在停止 PC 透明字幕客户端..." -ForegroundColor Cyan; Stop-ProjectProcesses "client" }
    "start-all"    { Start-Server; Start-Client }
    "stop-all"     {
        Write-Host "[停止] 正在停止 PC 透明字幕客户端..." -ForegroundColor Cyan
        Stop-ProjectProcesses "client"
        Write-Host "[停止] 正在停止 PC 推理服务端..." -ForegroundColor Cyan
        Stop-ProjectProcesses "server"
    }
    "status"       { Show-Status }
}
