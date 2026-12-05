# CineDeck 一键将 Rust 核心大脑交叉编译到 Android (.so) 并生成 Kotlin UniFFI 绑定
# 无需 cargo-ndk，直接使用 rust-core/.cargo/config.toml 中配置的 Android NDK clang

$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $PSScriptRoot
$RustDir = Join-Path $RootDir "rust-core"
$JniLibsDir = Join-Path $RootDir "android\app\src\main\jniLibs"
$UniffiOutDir = Join-Path $RootDir "android\app\src\main\uniffi"

Write-Host "[1/3] 交叉编译 Rust -> Android arm64-v8a & armeabi-v7a ..." -ForegroundColor Cyan
Set-Location $RustDir
cargo build --target aarch64-linux-android --release
cargo build --target armv7-linux-androideabi --release

New-Item -ItemType Directory -Force (Join-Path $JniLibsDir "arm64-v8a") | Out-Null
New-Item -ItemType Directory -Force (Join-Path $JniLibsDir "armeabi-v7a") | Out-Null
Copy-Item -Force "target\aarch64-linux-android\release\libcinedeck_core.so" (Join-Path $JniLibsDir "arm64-v8a\libcinedeck_core.so")
Copy-Item -Force "target\armv7-linux-androideabi\release\libcinedeck_core.so" (Join-Path $JniLibsDir "armeabi-v7a\libcinedeck_core.so")

Write-Host "[2/3] 生成 Kotlin UniFFI 桥接代码 ..." -ForegroundColor Cyan
cargo run --bin uniffi-bindgen -- generate --library (Join-Path $JniLibsDir "arm64-v8a\libcinedeck_core.so") --language kotlin --out-dir $UniffiOutDir

Write-Host "[3/3] 完成！.so 已放入 $JniLibsDir，Kotlin 绑定已输出到 $UniffiOutDir" -ForegroundColor Green
