$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$tools = Join-Path $root ".tools"
$sdk = Join-Path $tools "android-sdk"
New-Item -ItemType Directory -Force -Path $tools | Out-Null

function Test-Zip([string]$path) {
    if (-not (Test-Path $path)) { return $false }
    $stream = [IO.File]::OpenRead($path)
    try {
        return $stream.ReadByte() -eq 0x50 -and $stream.ReadByte() -eq 0x4B
    } finally {
        $stream.Close()
    }
}

function Get-Zip([string]$url, [string]$dest) {
    if (Test-Zip $dest) { return }
    if (Test-Path $dest) { Remove-Item $dest -Force }
    Write-Host "Baixando $url"
    & curl.exe -L --fail --retry 3 -o $dest $url
    if ($LASTEXITCODE -ne 0 -or -not (Test-Zip $dest)) {
        throw "Falha ao baixar $url"
    }
}

Get-Zip "https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse?project=jdk" (Join-Path $tools "jdk17.zip")
Get-Zip "https://services.gradle.org/distributions/gradle-8.10.2-bin.zip" (Join-Path $tools "gradle-8.10.2-bin.zip")
Get-Zip "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip" (Join-Path $tools "commandlinetools.zip")

$jdkHome = Get-ChildItem $tools -Directory | Where-Object { $_.Name -like "jdk-17*" } | Select-Object -First 1
if (-not $jdkHome) {
    Expand-Archive (Join-Path $tools "jdk17.zip") -DestinationPath $tools
    $jdkHome = Get-ChildItem $tools -Directory | Where-Object { $_.Name -like "jdk-17*" } | Select-Object -First 1
}
if (-not $jdkHome) { throw "JDK 17 não encontrado depois da extração." }

if (-not (Test-Path (Join-Path $tools "gradle-8.10.2\bin\gradle.bat"))) {
    Expand-Archive (Join-Path $tools "gradle-8.10.2-bin.zip") -DestinationPath $tools
}

$sdkmanager = Join-Path $sdk "cmdline-tools\latest\bin\sdkmanager.bat"
if (-not (Test-Path $sdkmanager)) {
    $tmp = Join-Path $tools "cmdtools-src"
    if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
    Expand-Archive (Join-Path $tools "commandlinetools.zip") -DestinationPath $tmp
    New-Item -ItemType Directory -Force -Path (Join-Path $sdk "cmdline-tools") | Out-Null
    $latest = Join-Path $sdk "cmdline-tools\latest"
    if (Test-Path $latest) { Remove-Item $latest -Recurse -Force }
    Move-Item (Join-Path $tmp "cmdline-tools") $latest
}

$env:JAVA_HOME = $jdkHome.FullName
$env:ANDROID_HOME = $sdk
$env:Path = "$($jdkHome.FullName)\bin;" + $env:Path
Write-Host "Java: $env:JAVA_HOME"

if (-not (Test-Path (Join-Path $sdk "platforms\android-34\android.jar"))) {
    $answers = Join-Path $tools "sdk-yes.txt"
    Set-Content -Path $answers -Value ((1..200 | ForEach-Object { "y" }) -join "`r`n") -Encoding ascii
    cmd /c "`"$sdkmanager`" --sdk_root=`"$sdk`" --licenses < `"$answers`""
    cmd /c "`"$sdkmanager`" --sdk_root=`"$sdk`" `"platforms;android-34`" `"build-tools;34.0.0`" `"platform-tools`""
    if (-not (Test-Path (Join-Path $sdk "platforms\android-34\android.jar"))) {
        throw "O Android SDK não instalou a plataforma 34."
    }
}

$sdkPath = ($sdk -replace '\\', '/')
Set-Content -Path (Join-Path $root "android\local.properties") -Value "sdk.dir=$sdkPath" -Encoding ascii

$gradle = Join-Path $tools "gradle-8.10.2\bin\gradle.bat"
Push-Location (Join-Path $root "android")
try {
    & $gradle assembleDebug --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "A compilação do APK falhou." }
} finally {
    Pop-Location
}

$apk = Join-Path $root "android\app\build\outputs\apk\debug\app-debug.apk"
if (-not (Test-Path $apk)) { throw "APK não encontrado." }
Write-Host "APK: $apk"
