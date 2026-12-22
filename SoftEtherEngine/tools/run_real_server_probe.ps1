param(
    [ValidateSet("real-server", "negative-tls")]
    [string]$Probe = "real-server",
    [ValidateSet(24, 29)]
    [int]$Api = 29,
    [Parameter(Mandatory = $true)]
    [string]$HostName,
    [Parameter(Mandatory = $true)]
    [string]$ServerIPv4,
    [int]$Port = 5555,
    [Parameter(Mandatory = $true)]
    [string]$Hub,
    [Parameter(Mandatory = $true)]
    [string]$Username,
    [ValidateSet("password", "anonymous")]
    [string]$AuthMethod = "password",
    [Security.SecureString]$Password,
    [ValidateSet("custom-ca", "platform")]
    [string]$TlsTrustSource = "custom-ca",
    [string]$CaCertificateDerPath = "",
    [string]$BundleRoot = (Get-Location).Path,
    [string]$Serial = ""
)

$ErrorActionPreference = "Stop"

function Invoke-Adb {
    param([string[]]$Arguments)
    if ($Serial) { & adb -s $Serial @Arguments }
    else { & adb @Arguments }
    if ($LASTEXITCODE -ne 0) {
        throw "adb command failed (exit $LASTEXITCODE): $($Arguments -join ' ')"
    }
}

$plainPassword = $null
$passwordPointer = [IntPtr]::Zero
$secretFileName = "vpnm-real-server-password.tmp"
$scriptExitCode = 0
$caDerBase64 = $null

function Send-SecretToAppPrivateFile {
    param([string]$PackageName, [string]$FileName, [string]$Secret)
    $start = [Diagnostics.ProcessStartInfo]::new()
    $start.FileName = "adb"
    $start.UseShellExecute = $false
    $start.RedirectStandardInput = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $deviceArgs = if ($Serial) { "-s $Serial " } else { "" }
    $remoteCommand = "cat > files/$FileName"
    $quotedRemoteCommand = [char]34 + $remoteCommand + [char]34
    $start.Arguments = "$deviceArgs shell run-as $PackageName sh -c $quotedRemoteCommand"
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $start
    if (-not $process.Start()) { throw "Could not start adb secret transfer." }
    $secretBytes = [Text.UTF8Encoding]::new($false).GetBytes($Secret)
    try {
        $process.StandardInput.BaseStream.Write($secretBytes, 0, $secretBytes.Length)
        $process.StandardInput.BaseStream.Flush()
    } finally {
        [Array]::Clear($secretBytes, 0, $secretBytes.Length)
        $process.StandardInput.Close()
    }
    $stdout = $process.StandardOutput.ReadToEnd()
    $stderr = $process.StandardError.ReadToEnd()
    $process.WaitForExit()
    if ($process.ExitCode -ne 0) {
        throw "Secure app-private password transfer failed: $stderr $stdout"
    }
}
try {
    if (-not (Get-Command adb -ErrorAction SilentlyContinue)) {
        throw "adb was not found. Install Android Platform Tools and add adb.exe to PATH."
    }
    if ($Port -lt 1 -or $Port -gt 65535) { throw "Port must be in 1..65535." }
    if ($ServerIPv4 -notmatch '^(\d{1,3}\.){3}\d{1,3}$') {
        throw "ServerIPv4 must be a numeric IPv4 address used by the test DNS callback."
    }
    if ($TlsTrustSource -eq "custom-ca") {
        if ([string]::IsNullOrWhiteSpace($CaCertificateDerPath) -or
            -not (Test-Path -LiteralPath $CaCertificateDerPath -PathType Leaf)) {
            throw "-CaCertificateDerPath is required for -TlsTrustSource custom-ca."
        }
        $caDerBytes = [IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $CaCertificateDerPath).Path)
        if ($caDerBytes.Length -eq 0) { throw "CA certificate DER file is empty." }
        $caDerBase64 = [Convert]::ToBase64String($caDerBytes)
        [Array]::Clear($caDerBytes, 0, $caDerBytes.Length)
    } elseif (-not [string]::IsNullOrWhiteSpace($CaCertificateDerPath)) {
        throw "Do not pass -CaCertificateDerPath in platform mode; it would mask platform trust-store behavior."
    }
    if ($Probe -eq "negative-tls" -and $TlsTrustSource -ne "custom-ca") {
        throw "The negative TLS probe requires -TlsTrustSource custom-ca and a private CA certificate."
    }
    if ($Probe -eq "negative-tls" -and $AuthMethod -ne "password") {
        throw "The negative TLS probe currently requires password authentication."
    }

    if ($AuthMethod -eq "password") {
        if (-not $Password) {
            $Password = Read-Host -AsSecureString -Prompt "Disposable SoftEther test-account password"
        }
        $passwordPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($Password)
        $plainPassword = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($passwordPointer)
    } elseif ($Password) {
        throw "Do not supply -Password when -AuthMethod anonymous is selected."
    }

    $apiDir = Join-Path $BundleRoot "API$Api"
    $appCandidates = @(
        (Join-Path $apiDir "softether-consumer-api$Api.apk"),
        (Join-Path $apiDir "consumer-debug.apk")
    )
    $testCandidates = @(
        (Join-Path $apiDir "softether-consumer-api$Api-androidTest.apk"),
        (Join-Path $apiDir "consumer-debug-androidTest.apk")
    )
    $appApk = $appCandidates | Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
    $testApk = $testCandidates | Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
    if (-not $appApk -or -not $testApk) {
        throw "App/test APKs not found. Extract the API$Api artifacts into '$apiDir'."
    }

    $readyDevices = @(& adb devices | Select-Object -Skip 1 | Where-Object { $_ -match '^\S+\s+device$' })
    if ($Serial) {
        if (-not ($readyDevices | Where-Object { $_ -match ("^" + [regex]::Escape($Serial) + "\s+device$") })) {
            throw "Requested device '$Serial' is not connected and authorized."
        }
    } elseif ($readyDevices.Count -ne 1) {
        throw "Connect and authorize exactly one Android device, or pass -Serial <adb-serial>. Found $($readyDevices.Count) ready devices."
    } else {
        $Serial = ($readyDevices[0] -split "\s+")[0]
    }

    $sdk = [int]((Invoke-Adb @("shell", "getprop", "ro.build.version.sdk")) -join "").Trim()
    $abi = ((Invoke-Adb @("shell", "getprop", "ro.product.cpu.abi")) -join "").Trim()
    if ($sdk -lt $Api) { throw "Device API $sdk is below the selected API$Api test package." }
    if ($abi -notmatch "arm64-v8a") { throw "Device ABI '$abi' is not arm64-v8a; this POC packages ARM64 only." }

    $package = "vn.unlimit.softether.engine.consumer.api$Api"
    $runner = "$package.test/androidx.test.runner.AndroidJUnitRunner"
    if ($Probe -eq "negative-tls") {
        $testClass = "vn.unlimit.softether.engine.consumer.SoftEtherInvalidCertificateTest"
        $expectedTestResult = "OK (2 tests)"
        $requiredMarkers = @(
            "INVALID_CERT_REJECTED_PASS trust_anchor=false",
            "INVALID_CERT_REJECTED_PASS trust_anchor=true",
            "INVALID_CERT_SESSION_TEARDOWN_PASS trust_anchor=false",
            "INVALID_CERT_SESSION_TEARDOWN_PASS trust_anchor=true"
        )
        $logFile = Join-Path $BundleRoot "softether-negative-tls-api$Api-results.txt"
    } else {
        $testClass = "vn.unlimit.softether.engine.consumer.SoftEtherRealServerIntegrationTest#authenticatesAndObtainsIpv4ConfigurationFromRealServer"
        $expectedTestResult = "OK (1 test)"
        $requiredMarkers = @("REAL_SERVER_AUTH_DHCP_PASS", "REAL_SERVER_SESSION_TEARDOWN_PASS")
        $logFile = Join-Path $BundleRoot "softether-real-server-api$Api-results.txt"
    }

    Write-Host "Device: $Serial | Android API $sdk | ABI $abi"
    Write-Host "Target: $HostName ($ServerIPv4):$Port | Hub: $Hub | User: $Username"
    Write-Host "Removing any older probe install to avoid debug-signature conflicts..."
    foreach ($oldPackage in @($package, "$package.test")) {
        if ($Serial) { & adb -s $Serial uninstall $oldPackage 2>$null | Out-Null }
        else { & adb uninstall $oldPackage 2>$null | Out-Null }
    }

    Write-Host "Installing isolated SoftEther real-server probe APKs..."
    Invoke-Adb @("install", "-r", $appApk) | Out-Host
    Invoke-Adb @("install", "-r", $testApk) | Out-Host
    Invoke-Adb @("logcat", "-c") | Out-Null

    if ($AuthMethod -eq "password") {
        Write-Host "Transferring the disposable password through adb stdin into app-private storage..."
        Send-SecretToAppPrivateFile -PackageName $package -FileName $secretFileName -Secret $plainPassword
    } else {
        Write-Host "Anonymous authentication selected; no password is requested or staged."
    }

    if ($Probe -eq "negative-tls") { Write-Host "Running both negative TLS rejection probes..." }
    else { Write-Host "Running real SoftEther authentication + IPv4 DHCP integration test..." }
    $testArgs = @(
        "shell", "am", "instrument", "-w",
        "-e", "class", $testClass,
        "-e", "host", $HostName,
        "-e", "dns_ipv4", $ServerIPv4,
        "-e", "port", "$Port",
        "-e", "hub", $Hub,
        "-e", "username", $Username,
        "-e", "auth_method", $AuthMethod,
        "-e", "tls_trust_source", $TlsTrustSource
    )
    if ($AuthMethod -eq "password") {
        $testArgs += @("-e", "password_file", $secretFileName)
    }
    $testArgs += @(
    )
    if ($TlsTrustSource -eq "custom-ca") {
        $testArgs += @("-e", "ca_der_base64", $caDerBase64)
    }
    $testArgs += $runner
    if ($Serial) { $output = & adb -s $Serial @testArgs 2>&1 }
    else { $output = & adb @testArgs 2>&1 }
    $exitCode = $LASTEXITCODE
    $output | Tee-Object -FilePath $logFile | Out-Host
    Invoke-Adb @("shell", "run-as", $package, "rm", "-f", "files/$secretFileName") | Out-Null

    $logcat = if ($Serial) {
        & adb -s $Serial logcat -d -v threadtime 2>&1
    } else {
        & adb logcat -d -v threadtime 2>&1
    }
    $logcat | Add-Content -LiteralPath $logFile

    $instrumentationText = [string]::Join([Environment]::NewLine, $output)
    $logcatText = [string]::Join([Environment]::NewLine, $logcat)
    $missingMarkers = @($requiredMarkers | Where-Object { -not $logcatText.Contains($_) })
    if ($exitCode -ne 0 -or
        $instrumentationText -notmatch [regex]::Escape($expectedTestResult) -or
        $missingMarkers.Count -gt 0) {
        Write-Host "FAIL: $Probe did not reach every required PASS marker." -ForegroundColor Red
        if ($missingMarkers.Count -gt 0) {
            Write-Host ("Missing Logcat markers: " + ($missingMarkers -join ", "))
        }
        Write-Host "Full instrumentation output and logcat: $logFile"
        $scriptExitCode = 1
    } else {
        if ($Probe -eq "negative-tls") {
            Write-Host "PASS: untrusted-chain and trusted-but-wrong-hostname certificates were both rejected and torn down." -ForegroundColor Green
        } else {
            Write-Host "PASS: real SoftEther authentication, IPv4 configuration and native teardown." -ForegroundColor Green
        }
        Write-Host "Result log: $logFile"
    }
}
catch {
    Write-Error $_
    $scriptExitCode = 1
}
finally {
    if ($secretFileName -and $package -and (Get-Command adb -ErrorAction SilentlyContinue)) {
        try { Invoke-Adb @("shell", "run-as", $package, "rm", "-f", "files/$secretFileName") | Out-Null } catch { }
    }
    if ($passwordPointer -ne [IntPtr]::Zero) {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($passwordPointer)
    }
    $plainPassword = $null
    $caDerBase64 = $null
}
exit $scriptExitCode
