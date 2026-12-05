# 一键清洗上游 TVBox 订阅 -> 生成 CineDeck 专属纯净源 sources\cinedeck.json
$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $PSScriptRoot
Set-Location (Join-Path $RootDir "rust-core")

cargo run --release --bin cinedeck-sync -- ..\sources\upstream.txt ..\sources\cinedeck.json
New-Item -ItemType Directory -Force (Join-Path $RootDir "android\app\src\main\assets") | Out-Null
Copy-Item -Force (Join-Path $RootDir "sources\cinedeck.json") (Join-Path $RootDir "android\app\src\main\assets\cinedeck.json")
Write-Host "已同步更新内置开箱源: android\app\src\main\assets\cinedeck.json" -ForegroundColor Green
