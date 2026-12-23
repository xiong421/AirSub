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

# 1. 拉取 llama.cpp 与 sherpa-onnx Android 16KB 对齐预编译库
$LlamaSrc = Join-Path $DepsDir "llama.cpp"
if (-not (Test-Path $LlamaSrc)) {
    Write-Host "[1/5] 正在克隆 llama.cpp..."
    git clone --depth 1 https://github.com/ggml-org/llama.cpp.git $LlamaSrc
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

# 2. 交叉编译 Android arm64-v8a 16KB 对齐版 llama.cpp（开启 Arm KleidiAI）
$LlamaBuildDir = Join-Path $DepsDir "build-llama-android-arm64"
$LlamaBinDir = Join-Path $LlamaBuildDir "bin"
if (-not $SkipLlamaBuild -or -not (Test-Path (Join-Path $LlamaBinDir "libllama.so"))) {
    Write-Host "[2/5] 正在编译 Android arm64 16KB 对齐版 llama.cpp (KleidiAI + fp16 + dotprod)..."
    $toolchain = (Join-Path $NdkDir "build\cmake\android.toolchain.cmake") -replace "\\", "/"
    cmake -S $LlamaSrc -B $LlamaBuildDir -G Ninja `
        -DCMAKE_TOOLCHAIN_FILE="$toolchain" `
        -DANDROID_ABI=arm64-v8a `
        -DANDROID_PLATFORM=android-29 `
        -DANDROID_STL=c++_shared `
        -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON `
        -DCMAKE_BUILD_TYPE=Release `
        -DBUILD_SHARED_LIBS=ON `
        -DGGML_CPU_KLEIDIAI=ON `
        -DGGML_OPENMP=OFF `
        -DGGML_LLAMAFILE=OFF `
        -DGGML_CPU_ARM_ARCH="armv8.2-a+fp16+dotprod" `
        -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384" `
        -DLLAMA_BUILD_TESTS=OFF `
        -DLLAMA_BUILD_EXAMPLES=OFF `
        -DLLAMA_BUILD_SERVER=OFF `
        -DLLAMA_BUILD_TOOLS=OFF `
        -DLLAMA_CURL=OFF
    if ($LASTEXITCODE -ne 0) { throw "CMake 配置 llama.cpp 失败" }
    cmake --build $LlamaBuildDir --target llama ggml ggml-base ggml-cpu -j 8
    if ($LASTEXITCODE -ne 0) { throw "编译 llama.cpp 失败" }
}

# 3. 交叉编译 Rust 核心库 libairsub_core.so (aarch64-linux-android, 16KB 对齐)
Write-Host "[3/5] 正在使用 cargo-ndk 编译 libairsub_core.so (arm64-v8a)..."
$env:AIRSUB_SHERPA_INCLUDE_DIR = Join-Path $RustRoot "vendor"
$env:AIRSUB_SHERPA_LIB_DIR = $SherpaLibDir
$env:AIRSUB_LLAMA_INCLUDE_DIR = Join-Path $LlamaSrc "include"
$env:AIRSUB_GGML_INCLUDE_DIR = Join-Path $LlamaSrc "ggml\include"
$env:AIRSUB_LLAMA_LIB_DIR = $LlamaBinDir

Push-Location $RustRoot
try {
    cargo ndk -t arm64-v8a -P 29 -o (Join-Path $AndroidOfflineDir "app\src\main\jniLibs") build --release -p airsub-android-ffi
    if ($LASTEXITCODE -ne 0) { throw "cargo-ndk 编译 libairsub_core.so 失败" }
} finally {
    Pop-Location
}

# 4. 聚合全部运行期 16KB 对齐原生 .so 到 jniLibs/arm64-v8a，剥离调试符号压缩 APK 体积并校验 16KB 页对齐
Write-Host "[4/5] 正在整理 jniLibs/arm64-v8a 原生库、剥离调试符号并校验 16KB 页对齐..."
$cppShared = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib\aarch64-linux-android\libc++_shared.so"
Copy-Item $cppShared $JniArm64Dir -Force
Copy-Item (Join-Path $SherpaLibDir "libonnxruntime.so") $JniArm64Dir -Force
Copy-Item (Join-Path $SherpaLibDir "libsherpa-onnx-c-api.so") $JniArm64Dir -Force
foreach ($lib in @("libllama.so", "libggml.so", "libggml-base.so", "libggml-cpu.so")) {
    Copy-Item (Join-Path $LlamaBinDir $lib) $JniArm64Dir -Force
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
