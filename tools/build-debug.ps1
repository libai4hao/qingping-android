$ErrorActionPreference = 'Stop'
Set-Location (Split-Path -Parent $PSScriptRoot)

if (-not (Get-Command gradle -ErrorAction SilentlyContinue)) {
    throw '未找到系统 Gradle。请安装 Gradle 8.9，或在 Android Studio 中使用 Gradle 同步/构建。'
}

if (-not (Test-Path '.\gradlew.bat')) {
    Write-Host '首次构建：生成 Gradle Wrapper 8.9 ...'
    gradle wrapper --gradle-version 8.9
}

Write-Host '构建清屏 Debug APK ...'
.\gradlew.bat :app:assembleDebug
Write-Host '完成：app\build\outputs\apk\debug\app-debug.apk'
