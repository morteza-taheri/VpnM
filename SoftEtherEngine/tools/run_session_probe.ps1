param(
    [ValidateSet(24, 29)]
    [int]$Api = 29,
    [string]$BundleRoot = (Get-Location).Path,
    [string]$Serial = ""
)
$ErrorActionPreference = "Stop"
function Invoke-Adb {
    param([string[]]$Arguments)
    if ($Serial) { & adb -s $Serial @Arguments } else { & adb @Arguments }
    if ($LASTEXITCODE -ne 0) { throw "adb command failed (exit $LASTEXITCODE): $($Arguments -join ' ')" }
}
try {
    if (-not (Get-Command adb -ErrorAction SilentlyContinue)) {
        throw "adb was not found. Install Android Platform Tools and add adb.exe to PATH."
    }
    $apiDir = Join-Path $BundleRoot "API$Api"
    $appApk = Join-Path $apiDir "softether-consumer-api$Api.apk"
    $testApk = Join-Path $apiDir "softether-consumer-api$Api-androidTest.apk"
    foreach ($file in @($appApk, $testApk)) {
        if (-not (Test-Path -LiteralPath $file -PathType Leaf)) {
            throw "Required APK is missing: $file (extract the complete softether-session-probe-final.zip first)"
        }
    }
    $devices = @(& adb devices | Select-Object -Skip 1 | Where-Object { $_ -match "^\S+\s+device$" })
    if ($Serial) {
        if (-not ($devices | Where-Object { $_ -match ("^" + [regex]::Escape($Serial) + "\s+device$") })) {
            throw "Requested device '$Serial' is not connected and authorized."
        }
    } elseif ($devices.Count -ne 1) {
        throw "Connect and authorize exactly one Android device, or pass -Serial <adb-serial>. Found $($devices.Count) ready devices."
    } else { $Serial = ($devices[0] -split "\s+")[0] }
    $sdk = [int]((Invoke-Adb @("shell", "getprop", "ro.build.version.sdk")) -join "").Trim()
    $abi = ((Invoke-Adb @("shell", "getprop", "ro.product.cpu.abi")) -join "").Trim()
    if ($sdk -lt 24) { throw "Device API $sdk is below this POC's minSdk 24." }
    if ($abi -notmatch "arm64-v8a") { throw "Device ABI '$abi' is not arm64-v8a; this POC packages ARM64 only." }
    Write-Host "Device: $Serial | Android API $sdk | ABI $abi"
    Write-Host "Installing isolated SoftEther POC API$Api APKs..."
    Invoke-Adb @("install", "-r", $appApk) | Out-Host
    Invoke-Adb @("install", "-r", $testApk) | Out-Host
    $package = "vn.unlimit.softether.engine.consumer.api$Api"
    $runner = "$package.test/androidx.test.runner.AndroidJUnitRunner"
    $testClass = "vn.unlimit.softether.engine.consumer.SoftEtherHeadlessRuntimeTest#nativeSessionLoopbackStartStopJoinsWorkers"
    $logFile = Join-Path $BundleRoot "softether-session-probe-api$Api-results.txt"
    Invoke-Adb @("logcat", "-c") | Out-Null
    Write-Host "Running native Session loopback lifecycle test..."
    $output = if ($Serial) {
        & adb -s $Serial shell am instrument -w -e class $testClass $runner 2>&1
    } else { & adb shell am instrument -w -e class $testClass $runner 2>&1 }
    $exitCode = $LASTEXITCODE
    $output | Tee-Object -FilePath $logFile | Out-Host
    # Keep the complete post-run logcat: Mayaqua/Cedar diagnostics use
    # native log tags that are not the instrumentation tag.
    $logcat = if ($Serial) {
        & adb -s $Serial logcat -d -v threadtime 2>&1
    } else { & adb logcat -d -v threadtime 2>&1 }
    $logcat | Add-Content -LiteralPath $logFile
    $instrumentationText = [string]::Join([Environment]::NewLine, $output)
    $logcatText = [string]::Join([Environment]::NewLine, $logcat)
    if ($exitCode -ne 0 -or $instrumentationText -notmatch "OK \(1 test\)" -or
        $logcatText -notmatch "LIFECYCLE_CASE_6_DNS_CALLBACK_PASS" -or
        $logcatText -notmatch "LIFECYCLE_CASE_6_TCP_HOOK_DIRECT_PASS" -or
        $logcatText -notmatch "LIFECYCLE_CASE_6_SOCKET_CALLBACK_PASS" -or
        $logcatText -notmatch "LIFECYCLE_CASE_6_NATIVE_SESSION_START_STOP_PASS") {
        Write-Host "Session probe did not produce all expected PASS markers." -ForegroundColor Red
        Write-Host "Full instrumentation output and filtered logcat: $logFile"
        exit 1
    }
    Write-Host "PASS: native Session reached the socket callback and completed teardown." -ForegroundColor Green
    Write-Host "Result log: $logFile"
    exit 0
}
catch { Write-Error $_; exit 1 }
