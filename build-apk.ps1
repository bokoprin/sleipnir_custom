$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RustDir = Join-Path $RootDir "rust-core"
$AndroidDir = Join-Path $RootDir "android"
$JniLibsDir = Join-Path $AndroidDir "app\src\main\jniLibs"
$DistDir = Join-Path $RootDir "dist"

$SdkDir = if ($env:ANDROID_HOME) {
    $env:ANDROID_HOME
} elseif ($env:ANDROID_SDK_ROOT) {
    $env:ANDROID_SDK_ROOT
} else {
    Join-Path $env:LOCALAPPDATA "Android\Sdk"
}
if (-not (Test-Path $SdkDir)) {
    throw "Android SDK not found at $SdkDir. Set ANDROID_HOME or ANDROID_SDK_ROOT."
}
$env:ANDROID_HOME = $SdkDir
$env:ANDROID_SDK_ROOT = $SdkDir

$NdkDir = Get-ChildItem "$SdkDir\ndk" -Directory | Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
if (-not $NdkDir) {
    throw "Android NDK not found under $SdkDir\ndk"
}
$env:ANDROID_NDK_HOME = $NdkDir

$GradleBat = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.9-bin" -Recurse -Filter "gradle.bat" | Select-Object -First 1 -ExpandProperty FullName
if (-not $GradleBat) {
    throw "gradle.bat not found in $env:USERPROFILE\.gradle\wrapper\dists"
}

Write-Host "[1/3] Building Rust core (aarch64-linux-android release)..."
Push-Location $RustDir
try {
    cargo ndk -t arm64-v8a -o $JniLibsDir build --release
    if ($LASTEXITCODE -ne 0) { throw "cargo ndk failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}

Write-Host "[2/3] Building Android Release APK..."
Push-Location $AndroidDir
try {
    & $GradleBat assembleRelease --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Gradle assembleRelease failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}

Write-Host "[3/3] Packaging APK to dist/..."
New-Item -ItemType Directory -Force -Path $DistDir | Out-Null
$SrcApk = Join-Path $AndroidDir "app\build\outputs\apk\release\app-release.apk"
if (-not (Test-Path $SrcApk)) {
    throw "Expected APK not found at $SrcApk"
}
$OutApk = Join-Path $DistDir "SleipnirLite-v1.0.11-arm64-v8a.apk"
Copy-Item -Force $SrcApk $OutApk
$SizeKB = [math]::Round((Get-Item $OutApk).Length / 1KB, 1)
Write-Host "SUCCESS: $OutApk ($SizeKB KB)"
