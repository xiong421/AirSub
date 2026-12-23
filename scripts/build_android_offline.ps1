<#
.SYNOPSIS
一键编译「浮影字幕·离线版」全套原生 Rust/C++ 库并打包中文命名 APK（支持 Android 16 16KB 内存页对齐）。
#>
param(
    [string]$AndroidSdk = "",
    [string]$NdkDir = "",
    [string]$BuildType = "release",
    [switch]$SkipLlamaBuild
)

$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$RustRoot = Join-Path $RepoRoot "rust_core"
$DepsDir = Join-Path $RustRoot ".deps"
$AndroidOfflineDir = Join-Path $RepoRoot "android_offline"
$JniArm64Dir = Join-Path $AndroidOfflineDir "app\src\main\jniLibs\arm64-v8a"
$SherpaVersion = "v1.13.4"

if (-not $AndroidSdk) {
    if ($env:ANDROID_HOME) { $AndroidSdk = $env:ANDROID_HOME }
    elseif (Test-Path "D:\tools\android-sdk") { $AndroidSdk = "D:\tools\android-sdk" }
    elseif (Test-Path "$env:LOCALAPPDATA\Android\Sdk") { $AndroidSdk = "$env:LOCALAPPDATA\Android\Sdk" }
    else { throw "未找到 Android SDK，请设置 ANDROID_HOME 或传入 -AndroidSdk。" }
}

if (-not $NdkDir) {
    if ($env:ANDROID_NDK_HOME -and (Test-Path $env:ANDROID_NDK_HOME)) {
        $NdkDir = $env:ANDROID_NDK_HOME
    } else {
        $ndkRoot = Join-Path $AndroidSdk "ndk"
        $picked = Get-ChildItem $ndkRoot -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
        if (-not $picked) { throw "未找到 Android NDK (需 r27+)，请通过 sdkmanager 安装 ndk;28.2.13676358。" }
        $NdkDir = $picked.FullName
    }
}

$env:ANDROID_HOME = $AndroidSdk
$env:ANDROID_SDK_ROOT = $AndroidSdk
$env:ANDROID_NDK_HOME = $NdkDir
if (-not $env:JAVA_HOME -and (Test-Path "D:\tools\jdk-21")) {
    $env:JAVA_HOME = "D:\tools\jdk-21"
}

Write-Host "=== 浮影字幕·离线版 全链路构建 ===" -ForegroundColor Cyan
Write-Host "  Android SDK : $AndroidSdk"
Write-Host "  Android NDK : $NdkDir"

New-Item -ItemType Directory -Force -Path $DepsDir | Out-Null
New-Item -ItemType Directory -Force -Path $JniArm64Dir | Out-Null

# 1. 拉取 llama.cpp、Vulkan-Headers 与 sherpa-onnx Android 16KB 对齐预编译库
$LlamaSrc = Join-Path $DepsDir "llama.cpp"
if (-not (Test-Path $LlamaSrc)) {
    Write-Host "[1/5] 正在克隆 llama.cpp..."
    git clone --depth 1 https://github.com/ggml-org/llama.cpp.git $LlamaSrc
}
$VulkanHeadersSrc = Join-Path $DepsDir "Vulkan-Headers"
if (-not (Test-Path (Join-Path $VulkanHeadersSrc "include\vulkan\vulkan.hpp"))) {
    Write-Host "[1/5] 正在克隆 Khronos Vulkan-Headers (vulkan.hpp)..."
    git clone --depth 1 https://github.com/KhronosGroup/Vulkan-Headers.git $VulkanHeadersSrc
}

$SherpaDir = Join-Path $DepsDir "sherpa-onnx-android"
$SherpaLibDir = Join-Path $SherpaDir "jniLibs\arm64-v8a"
if (-not (Test-Path (Join-Path $SherpaLibDir "libsherpa-onnx-c-api.so"))) {
    Write-Host "[1/5] 正在下载 sherpa-onnx $SherpaVersion Android 库..."
    $tarPath = Join-Path $DepsDir "sherpa-onnx-$SherpaVersion-android.tar.bz2"
    if (-not (Test-Path $tarPath)) {
        curl.exe -fL "https://github.com/k2-fsa/sherpa-onnx/releases/download/$SherpaVersion/sherpa-onnx-$SherpaVersion-android.tar.bz2" -o $tarPath
    }
    New-Item -ItemType Directory -Force -Path $SherpaDir | Out-Null
    python -c "import tarfile; t=tarfile.open(r'$tarPath','r:bz2'); t.extractall(r'$SherpaDir'); t.close()"
}

# 2. 交叉编译 Android arm64-v8a 16KB 对齐版 llama.cpp（Vulkan GPU + CPU 全变体含 i8mm/SVE2/SME + KleidiAI）
$LlamaBuildDir = Join-Path $DepsDir "build-llama-android-arm64-vk"
$LlamaBinDir = Join-Path $LlamaBuildDir "bin"
if (-not $SkipLlamaBuild -or -not (Test-Path (Join-Path $LlamaBinDir "libggml-vulkan.so"))) {
    Write-Host "[2/5] 正在编译 Android arm64 16KB 对齐版 llama.cpp (Vulkan GPU + CPU i8mm 全变体 + KleidiAI)..."
    $toolchain = (Join-Path $NdkDir "build\cmake\android.toolchain.cmake") -replace "\\", "/"
    $vkInc = (Join-Path $VulkanHeadersSrc "include") -replace "\\", "/"
    $shaderTools = Join-Path $NdkDir "shader-tools\windows-x86_64"
    $vcvars = "D:\Program Files\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat"
    if (-not (Test-Path $vcvars)) {
        $vswhere = "C:\Program Files (x86)\Microsoft Visual Studio\Installer\vswhere.exe"
        if (Test-Path $vswhere) {
            $vsInst = & $vswhere -latest -property installationPath
            $vcvars = Join-Path $vsInst "VC\Auxiliary\Build\vcvars64.bat"
        }
    }
    $cmdScript = Join-Path $DepsDir "run_cmake_vk.cmd"
    $cmdLines = @(
        "@echo off",
        "if exist `"$vcvars`" call `"$vcvars`"",
        "set `"PATH=$shaderTools;%PATH%`"",
        "cmake -S `"$LlamaSrc`" -B `"$LlamaBuildDir`" -G Ninja -DCMAKE_TOOLCHAIN_FILE=`"$toolchain`" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_shared -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON -DGGML_CPU_ALL_VARIANTS=ON -DGGML_CPU_KLEIDIAI=ON -DGGML_VULKAN=ON -DVulkan_INCLUDE_DIR=`"$vkInc`" -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF -DCMAKE_SHARED_LINKER_FLAGS=`"-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`" -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_CURL=OFF",
        "if errorlevel 1 exit /b 1",
        "cmake --build `"$LlamaBuildDir`" --target llama ggml ggml-base ggml-vulkan ggml-cpu-android_armv8.0_1 ggml-cpu-android_armv8.2_1 ggml-cpu-android_armv8.2_2 ggml-cpu-android_armv8.6_1 ggml-cpu-android_armv9.0_1 ggml-cpu-android_armv9.2_1 ggml-cpu-android_armv9.2_2 -j 8"
    )
    Set-Content -Path $cmdScript -Value ($cmdLines -join "`r`n") -Encoding ASCII
    cmd.exe /c "`"$cmdScript`""
    if ($LASTEXITCODE -ne 0) { throw "编译 Vulkan + CPU 全变体 llama.cpp 失败" }
}

# 3. 交叉编译 Rust 核心库 libairsub_core.so (aarch64-linux-android, 16KB 对齐)
Write-Host "[3/5] 正在使用 cargo-ndk 编译 libairsub_core.so (arm64-v8a)..."
$env:AIRSUB_SHERPA_INCLUDE_DIR = Join-Path $RustRoot "vendor"
$env:AIRSUB_SHERPA_LIB_DIR = $SherpaLibDir
$env:AIRSUB_LLAMA_INCLUDE_DIR = Join-Path $LlamaSrc "include"
$env:AIRSUB_GGML_INCLUDE_DIR = Join-Path $LlamaSrc "ggml\include"
$env:AIRSUB_LLAMA_LIB_DIR = $LlamaBinDir
$env:AIRSUB_LLAMA_BACKEND_DL = "1"

Push-Location $RustRoot
try {
    cargo ndk -t arm64-v8a -P 29 -o (Join-Path $AndroidOfflineDir "app\src\main\jniLibs") build --release -p airsub-android-ffi
    if ($LASTEXITCODE -ne 0) { throw "cargo-ndk 编译 libairsub_core.so 失败" }
} finally {
    Pop-Location
}

# 4. 聚合全部运行期 16KB 对齐原生 .so 到 jniLibs/arm64-v8a（先清理旧变体，再拷贝核心库+Vulkan+全部CPU变体）
Write-Host "[4/5] 正在整理 jniLibs/arm64-v8a 原生库、剥离调试符号并校验 16KB 页对齐..."
Get-ChildItem $JniArm64Dir -Filter "libggml*.so" -ErrorAction SilentlyContinue | Remove-Item -Force
$cppShared = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib\aarch64-linux-android\libc++_shared.so"
Copy-Item $cppShared $JniArm64Dir -Force
Copy-Item (Join-Path $SherpaLibDir "libonnxruntime.so") $JniArm64Dir -Force
Copy-Item (Join-Path $SherpaLibDir "libsherpa-onnx-c-api.so") $JniArm64Dir -Force
Copy-Item (Join-Path $LlamaBinDir "libllama.so") $JniArm64Dir -Force
Get-ChildItem $LlamaBinDir -Filter "libggml*.so" | ForEach-Object {
    Copy-Item $_.FullName $JniArm64Dir -Force
}

$llvmStrip = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe"
if (Test-Path $llvmStrip) {
    Get-ChildItem $JniArm64Dir -Filter "*.so" | ForEach-Object {
        & $llvmStrip --strip-unneeded $_.FullName
    }
}

& (Join-Path $PSScriptRoot "verify_16kb_alignment.ps1") -JniLibsDir $JniArm64Dir -NdkDir $NdkDir
if ($LASTEXITCODE -ne 0) { throw "jniLibs 16KB 页对齐校验未通过" }

# 5. 内嵌轻量 silero_vad.onnx 到 assets（约 2.1MB，零流量开箱即用）并用 Gradle 打包中文命名独立 APK
Write-Host "[5/5] 正在准备内嵌 Silero VAD 并打包独立离线版 APK..."
$assetsDir = Join-Path $AndroidOfflineDir "app\src\main\assets"
New-Item -ItemType Directory -Force -Path $assetsDir | Out-Null
$bundledVad = Join-Path $assetsDir "silero_vad.onnx"
$localVenvVad = Join-Path $RepoRoot "server\.venv\Lib\site-packages\silero_vad\data\silero_vad.onnx"
if (-not (Test-Path $bundledVad)) {
    if (Test-Path $localVenvVad) {
        Copy-Item $localVenvVad $bundledVad -Force
    } else {
        curl.exe -fL "https://hf-mirror.com/onnx-community/silero-vad/resolve/main/onnx/model.onnx" -o $bundledVad
    }
}
$localProps = Join-Path $AndroidOfflineDir "local.properties"
if (-not (Test-Path $localProps)) {
    $escapedSdk = $AndroidSdk -replace "\\", "\\\\" -replace ":", "\:"
    Set-Content -Path $localProps -Value "sdk.dir=$escapedSdk" -Encoding ASCII
}

$gradleTask = if ($BuildType.ToLower() -eq "debug") { "assembleDebug" } else { "assembleRelease" }
Push-Location $AndroidOfflineDir
try {
    & .\gradlew.bat $gradleTask --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Gradle 打包失败" }
} finally {
    Pop-Location
}

$apkSub = if ($BuildType.ToLower() -eq "debug") { "debug" } else { "release" }
$apkOut = Get-ChildItem (Join-Path $AndroidOfflineDir "app\build\outputs\apk\$apkSub") -Filter "*.apk" | Select-Object -First 1
if (-not $apkOut) { throw "未找到生成的 APK 文件！" }

& (Join-Path $PSScriptRoot "verify_16kb_alignment.ps1") -ApkPath $apkOut.FullName -NdkDir $NdkDir
if ($LASTEXITCODE -ne 0) { throw "APK 16KB 页对齐校验未通过" }

$rootApk = Join-Path $RepoRoot $apkOut.Name
Copy-Item $apkOut.FullName $rootApk -Force

$sizeMb = [math]::Round($apkOut.Length / 1MB, 1)
Write-Host "`n=============================================" -ForegroundColor Green
Write-Host " 构建成功！产物已同步到项目根目录: $rootApk ($sizeMb MB)" -ForegroundColor Green
Write-Host "=============================================" -ForegroundColor Green
