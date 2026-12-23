<#
.SYNOPSIS
校验 APK 或 jniLibs 目录内全部 arm64-v8a .so 文件是否满足 Android 15/16 (API 35/36) 强制 16KB 内存页 ELF 对齐。
#>
param(
    [string]$JniLibsDir = "",
    [string]$ApkPath = "",
    [string]$NdkDir = ""
)

$ErrorActionPreference = "Stop"

function Resolve-NdkReadElf {
    param([string]$Hint)
    $candidates = @()
    if ($Hint) { $candidates += $Hint }
    if ($env:ANDROID_NDK_HOME) { $candidates += $env:ANDROID_NDK_HOME }
    if ($env:ANDROID_HOME) {
        $ndkRoot = Join-Path $env:ANDROID_HOME "ndk"
        if (Test-Path $ndkRoot) {
            Get-ChildItem $ndkRoot -Directory | Sort-Object Name -Descending | ForEach-Object { $candidates += $_.FullName }
        }
    }
    if (Test-Path "D:\tools\android-sdk\ndk") {
        Get-ChildItem "D:\tools\android-sdk\ndk" -Directory | Sort-Object Name -Descending | ForEach-Object { $candidates += $_.FullName }
    }
    foreach ($c in $candidates) {
        $p = Join-Path $c "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe"
        if (Test-Path $p) { return $p }
        $pLinux = Join-Path $c "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
        if (Test-Path $pLinux) { return $pLinux }
    }
    throw "未找到 NDK llvm-readelf，请传入 -NdkDir 或设置 ANDROID_NDK_HOME。"
}

$readelf = Resolve-NdkReadElf -Hint $NdkDir
Write-Host "[16KB校验] 使用工具: $readelf"

$soFiles = @()
$tempDir = $null

try {
    if ($ApkPath) {
        if (-not (Test-Path $ApkPath)) { throw "APK 不存在: $ApkPath" }
        $tempDir = Join-Path ([System.IO.Path]::GetTempPath()) ("airsub_16kb_" + [Guid]::NewGuid().ToString("N"))
        New-Item -ItemType Directory -Force -Path $tempDir | Out-Null
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkPath)
        try {
            $entries = $zip.Entries | Where-Object { $_.FullName -like "lib/arm64-v8a/*.so" }
            if ($entries.Count -eq 0) {
                throw "APK 中未找到任何 lib/arm64-v8a/*.so 文件！"
            }
            foreach ($e in $entries) {
                # 校验 APK 内是否未压缩存储（useLegacyPackaging = false）
                if ($e.CompressedLength -ne $e.Length) {
                    throw "APK 中 $($e.FullName) 被压缩存储 (Compressed=$($e.CompressedLength) != Length=$($e.Length))，违反 Android 15/16 16KB 直接 mmap 要求！"
                }
                $outFile = Join-Path $tempDir ([System.IO.Path]::GetFileName($e.FullName))
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($e, $outFile, $true)
                $soFiles += (Get-Item $outFile)
            }
        } finally {
            $zip.Dispose()
        }
    } elseif ($JniLibsDir) {
        $soFiles = Get-ChildItem -Path $JniLibsDir -Filter "*.so" -File
    } else {
        throw "请提供 -JniLibsDir 或 -ApkPath 参数。"
    }

    if ($soFiles.Count -eq 0) {
        throw "未找到任何待校验的 .so 文件。"
    }

    $failed = @()
    foreach ($so in $soFiles) {
        $lines = & $readelf -l $so.FullName | Select-String -Pattern "^\s*LOAD\s+"
        if ($lines.Count -eq 0) {
            $failed += "$($so.Name): 未读取到 PT_LOAD 段"
            continue
        }
        $allOk = $true
        foreach ($ln in $lines) {
            $parts = ($ln.Line.Trim() -split "\s+")
            $alignToken = $parts[-1]
            # 0x4000 = 16384, 0x10000 = 65536 (16KB 的整数倍也合规)
            $alignVal = [Convert]::ToInt64($alignToken, 16)
            if (($alignVal % 16384) -ne 0 -or $alignVal -lt 16384) {
                $allOk = $false
                $failed += "$($so.Name): 检测到非 16KB 对齐 PT_LOAD 段 (Align=$alignToken)"
            }
        }
        if ($allOk) {
            Write-Host "  [PASS] $($so.Name) -> 全部 PT_LOAD 段满足 16KB 对齐" -ForegroundColor Green
        }
    }

    if ($failed.Count -gt 0) {
        Write-Host "`n[FAIL] 16KB 内存页对齐校验失败:" -ForegroundColor Red
        $failed | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
        exit 1
    }

    Write-Host "`n[OK] 全部 $($soFiles.Count) 个 arm64-v8a .so 均通过 Android 16 (16KB 页) 强校验！" -ForegroundColor Cyan
} finally {
    if ($tempDir -and (Test-Path $tempDir)) {
        Remove-Item -Recurse -Force $tempDir -ErrorAction SilentlyContinue
    }
}
