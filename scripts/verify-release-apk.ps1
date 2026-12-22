param(
    [string]$ApkPath = "",
    [string]$ExpectedCertSha256 = "bc5e8fb1cc297b802d6195dcfac2427da7e435f6dbd992115aa22199b9557e9e",
    [switch]$SkipSha256File,
    [switch]$CheckAdb
)

$ErrorActionPreference = "Continue"
$repoRoot = Split-Path -Parent $PSScriptRoot
$gradleFile = Join-Path $repoRoot "app\build.gradle.kts"
$failures = 0

function Pass($label, $detail) {
    if ($detail) {
        Write-Host "[PASS] $label - $detail" -ForegroundColor Green
    } else {
        Write-Host "[PASS] $label" -ForegroundColor Green
    }
}

function Fail($label, $detail) {
    $script:failures++
    if ($detail) {
        Write-Host "[FAIL] $label - $detail" -ForegroundColor Red
    } else {
        Write-Host "[FAIL] $label" -ForegroundColor Red
    }
}

if (-not (Test-Path $gradleFile)) {
    Fail "Gradle config" "Missing $gradleFile"
    exit 1
}

$gradleText = Get-Content -Path $gradleFile -Raw
$versionNameMatch = [regex]::Match($gradleText, 'versionName\s*=\s*"([^"]+)"')
$versionCodeMatch = [regex]::Match($gradleText, 'versionCode\s*=\s*(\d+)')
if (-not $versionNameMatch.Success -or -not $versionCodeMatch.Success) {
    Fail "Gradle config" "Could not parse versionName/versionCode from app/build.gradle.kts"
    exit 1
}
$expectedVersionName = $versionNameMatch.Groups[1].Value
$expectedVersionCode = [int]$versionCodeMatch.Groups[1].Value

if ([string]::IsNullOrWhiteSpace($ApkPath)) {
    $ApkPath = Join-Path $repoRoot ("release\HeraScan-" + $expectedVersionName + ".apk")
} elseif (-not [System.IO.Path]::IsPathRooted($ApkPath)) {
    $ApkPath = Join-Path (Get-Location) $ApkPath
}
$ApkPath = [System.IO.Path]::GetFullPath($ApkPath)

Write-Host "Verifying APK: $ApkPath"
Write-Host "Expected: com.seninadin.herascan versionName=$expectedVersionName versionCode=$expectedVersionCode"

# Ensure JAVA_HOME is usable by apksigner.bat on Windows
if ([string]::IsNullOrWhiteSpace($env:JAVA_HOME) -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    $defaultJbr = "C:\Program Files\Android\Android Studio\jbr"
    if (Test-Path (Join-Path $defaultJbr "bin\java.exe")) {
        $env:JAVA_HOME = $defaultJbr
    }
}

# Resolve Android SDK
$sdkDir = ""
$localProps = Join-Path $repoRoot "local.properties"
if (Test-Path $localProps) {
    $sdkLine = Get-Content -Path $localProps | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1
    if ($sdkLine) {
        $sdkDir = ($sdkLine -replace '^sdk\.dir=', '') -replace '\\\\', '\' -replace '\\:', ':'
    }
}
if ([string]::IsNullOrWhiteSpace($sdkDir) -and -not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
    $sdkDir = $env:ANDROID_HOME
}
if ([string]::IsNullOrWhiteSpace($sdkDir) -or -not (Test-Path $sdkDir)) {
    Fail "Android SDK" "Could not resolve Android SDK from local.properties or ANDROID_HOME"
    exit 1
}

$buildToolsRoot = Join-Path $sdkDir "build-tools"
$latestBt = Get-ChildItem -Path $buildToolsRoot -Directory -ErrorAction SilentlyContinue |
    Sort-Object {
        $parts = $_.Name -split '[^\d]+' | Where-Object { $_ -ne '' }
        [int]$p0 = if ($parts.Count -gt 0) { [int]$parts[0] } else { 0 }
        [int]$p1 = if ($parts.Count -gt 1) { [int]$parts[1] } else { 0 }
        [int]$p2 = if ($parts.Count -gt 2) { [int]$parts[2] } else { 0 }
        "{0:D5}.{1:D5}.{2:D5}" -f $p0, $p1, $p2
    } -Descending |
    Select-Object -First 1

if (-not $latestBt) {
    Fail "Build Tools" "No build-tools directory found under $buildToolsRoot"
    exit 1
}

$apksigner = Join-Path $latestBt.FullName "apksigner.bat"
$aapt2 = Join-Path $latestBt.FullName "aapt2.exe"
$zipalign = Join-Path $latestBt.FullName "zipalign.exe"
$adb = Join-Path $sdkDir "platform-tools\adb.exe"

foreach ($tool in @($apksigner, $aapt2, $zipalign)) {
    if (-not (Test-Path $tool)) {
        Fail "Build Tools" "Missing required tool: $tool"
        exit 1
    }
}

# Check 1: File exists, ZIP integrity, and uncompressed resources.arsc
Add-Type -AssemblyName System.IO.Compression.FileSystem
if (-not (Test-Path $ApkPath)) {
    Fail "Check 1 (File & ZIP)" "APK file not found: $ApkPath"
    exit 1
}
$zip = $null
$dexEntries = @()
try {
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkPath)
    $arsc = $zip.GetEntry("resources.arsc")
    if (-not $arsc) {
        Fail "Check 1 (File & ZIP)" "Missing resources.arsc entry"
    } elseif ($arsc.Length -ne $arsc.CompressedLength) {
        Fail "Check 1 (File & ZIP)" "resources.arsc is compressed (Length=$($arsc.Length), Compressed=$($arsc.CompressedLength))"
    } else {
        $entryCount = $zip.Entries.Count
        $dexEntries = @($zip.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })
        # Drain streams to validate entry integrity/CRCs
        $buf = New-Object byte[] 65536
        foreach ($entry in $zip.Entries) {
            $s = $entry.Open()
            try {
                while ($s.Read($buf, 0, $buf.Length) -gt 0) { }
            } finally {
                $s.Dispose()
            }
        }
        Pass "Check 1 (File & ZIP)" "$entryCount entries valid, resources.arsc uncompressed ($($arsc.Length) bytes)"
    }
} catch {
    Fail "Check 1 (File & ZIP)" "ZIP integrity error: $($_.Exception.Message)"
}

# Check 2: aapt2 badging & versionCode monotonicity vs latest v* git tag
$badgingOut = & $aapt2 dump badging $ApkPath 2>&1 | Out-String
$badgingExit = $LASTEXITCODE
if ($badgingExit -ne 0) {
    Fail "Check 2 (aapt2 badging)" "aapt2 exited with code $badgingExit"
} else {
    $pkgOk = $badgingOut -match "package:\s+name='com\.seninadin\.herascan'\s+versionCode='(\d+)'\s+versionName='([^']+)'"
    $apkVc = if ($pkgOk) { [int]$Matches[1] } else { -1 }
    $apkVn = if ($pkgOk) { $Matches[2] } else { "" }
    $minSdkOk = $badgingOut -match "minSdkVersion:'24'"
    $targetSdkOk = $badgingOut -match "targetSdkVersion:'35'"
    $abiLine = ($badgingOut -split "`r?`n" | Where-Object { $_ -match '^native-code:' } | Select-Object -First 1)
    $abiOk = ($abiLine -match "'arm64-v8a'") -and ($abiLine -match "'armeabi-v7a'")

    if (-not $pkgOk) {
        Fail "Check 2 (aapt2 badging)" "Package name/version line missing or unexpected applicationId"
    } elseif ($apkVn -ne $expectedVersionName -or $apkVc -ne $expectedVersionCode) {
        Fail "Check 2 (aapt2 badging)" "APK version ($apkVn / $apkVc) does not match app/build.gradle.kts ($expectedVersionName / $expectedVersionCode)"
    } elseif (-not $minSdkOk -or -not $targetSdkOk) {
        Fail "Check 2 (aapt2 badging)" "Expected minSdkVersion=24 and targetSdkVersion=35"
    } elseif (-not $abiOk) {
        Fail "Check 2 (aapt2 badging)" "Missing arm64-v8a or armeabi-v7a in native-code line: $abiLine"
    } else {
        # Compare against latest v* git tag
        $tagOk = $true
        $latestTag = (git -C $repoRoot tag -l "v*" --sort=-v:refname 2>$null | Select-Object -First 1)
        $tagDetail = "no prior v* tag"
        if ($latestTag) {
            $tagGradle = git -C $repoRoot show "${latestTag}:app/build.gradle.kts" 2>$null | Out-String
            if ($LASTEXITCODE -eq 0 -and $tagGradle -match 'versionCode\s*=\s*(\d+)') {
                $tagVc = [int]$Matches[1]
                $tagDetail = "tag $latestTag versionCode=$tagVc"
                if ($apkVc -lt $tagVc) {
                    $tagOk = $false
                    Fail "Check 2 (aapt2 badging)" "APK versionCode ($apkVc) is lower than latest tag $latestTag ($tagVc)"
                }
            }
        }
        if ($tagOk) {
            Pass "Check 2 (aapt2 badging)" "com.seninadin.herascan $apkVn ($apkVc), minSdk 24, targetSdk 35, ABIs ok ($tagDetail)"
        }
    }
}

# Check 3: apksigner verification, v1+v2+v3 schemes, release cert pin, no Android Debug
# Pass --min-sdk-version 23 so apksigner also verifies the v1 (JAR) scheme even when minSdk >= 24.
$signOut = & $apksigner verify --min-sdk-version 23 --verbose --print-certs $ApkPath 2>&1 | Out-String
$signExit = $LASTEXITCODE
if ($signExit -ne 0) {
    Fail "Check 3 (Signature)" "apksigner exited with code $signExit`n$signOut"
} else {
    $signErrors = @()
    if ($signOut -notmatch '(?m)^Verifies\s*$') {
        $signErrors += "missing 'Verifies'"
    }
    if ($signOut -match 'Android Debug') {
        $signErrors += "signed with Android Debug certificate"
    }
    if ($signOut -notmatch 'Verified using v1 scheme \(JAR signing\):\s*true') {
        $signErrors += "v1 signing scheme is not true"
    }
    if ($signOut -notmatch 'Verified using v2 scheme \(APK Signature Scheme v2\):\s*true') {
        $signErrors += "v2 signing scheme is not true"
    }
    if ($signOut -notmatch 'Verified using v3 scheme \(APK Signature Scheme v3\):\s*true') {
        $signErrors += "v3 signing scheme is not true"
    }
    $certMatch = [regex]::Match($signOut, 'Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]+)')
    $actualCert = if ($certMatch.Success) { $certMatch.Groups[1].Value.ToLowerInvariant() } else { "" }
    $expectedCert = $ExpectedCertSha256.ToLowerInvariant()
    if ($actualCert -ne $expectedCert) {
        $signErrors += "cert SHA-256 mismatch (got '$actualCert', expected '$expectedCert')"
    }

    if ($signErrors.Count -gt 0) {
        Fail "Check 3 (Signature)" ($signErrors -join "; ")
    } else {
        Pass "Check 3 (Signature)" "v1=true, v2=true, v3=true, cert=$actualCert"
    }
}

# Check 4: zipalign 16KB page alignment
$alignOut = & $zipalign -c -P 16 -v 4 $ApkPath 2>&1 | Out-String
$alignExit = $LASTEXITCODE
if ($alignExit -ne 0 -or $alignOut -notmatch 'Verification successful') {
    Fail "Check 4 (zipalign -P 16)" "zipalign exited with code $alignExit"
} else {
    Pass "Check 4 (zipalign -P 16)" "Verification successful"
}

# Check 5: DEX header version <= 037 (minSdk 24 compatibility)
if (-not $zip) {
    Fail "Check 5 (DEX headers)" "ZIP archive unavailable"
} elseif ($dexEntries.Count -eq 0) {
    Fail "Check 5 (DEX headers)" "No classes*.dex entries found"
} else {
    $dexProblems = @()
    $dexInfo = @()
    foreach ($de in $dexEntries) {
        $hdr = New-Object byte[] 8
        $ds = $de.Open()
        try {
            $read = 0
            while ($read -lt 8) {
                $n = $ds.Read($hdr, $read, 8 - $read)
                if ($n -le 0) { break }
                $read += $n
            }
        } finally {
            $ds.Dispose()
        }
        $magic = [System.Text.Encoding]::ASCII.GetString($hdr)
        $isValidDex = ($read -eq 8) -and ($magic -match "^dex\n(\d{3})\x00$")
        if (-not $isValidDex) {
            $dexProblems += "$($de.FullName): invalid DEX header"
        } else {
            $dexVer = [int]$Matches[1]
            $dexInfo += "$($de.FullName)=v$($Matches[1])"
            if ($dexVer -ne 35 -and $dexVer -ne 37) {
                $dexProblems += "$($de.FullName): version $dexVer exceeds minSdk 24 limit (035/037)"
            }
        }
    }
    if ($dexProblems.Count -gt 0) {
        Fail "Check 5 (DEX headers)" ($dexProblems -join "; ")
    } else {
        Pass "Check 5 (DEX headers)" ($dexInfo -join ", ")
    }
}

if ($zip) {
    $zip.Dispose()
}

# Check 6: SHA-256 sidecar verification
if ($SkipSha256File) {
    Write-Host "[SKIP] Check 6 (SHA-256 sidecar) - skipped by -SkipSha256File" -ForegroundColor Yellow
} else {
    $shaFile = "$ApkPath.sha256"
    if (-not (Test-Path $shaFile)) {
        Fail "Check 6 (SHA-256 sidecar)" "Missing sidecar file: $shaFile"
    } else {
        $line = (Get-Content -Path $shaFile | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -First 1)
        if (-not $line) {
            Fail "Check 6 (SHA-256 sidecar)" "Sidecar file is empty: $shaFile"
        } else {
            $recorded = (($line.Trim() -split '\s+')[0]).ToLowerInvariant()
            $actual = (Get-FileHash -Algorithm SHA256 -Path $ApkPath).Hash.ToLowerInvariant()
            if ($recorded -ne $actual) {
                Fail "Check 6 (SHA-256 sidecar)" "Mismatch (sidecar=$recorded, actual=$actual)"
            } else {
                Pass "Check 6 (SHA-256 sidecar)" $actual
            }
        }
    }
}

# Check 7: Optional ADB install check
if ($CheckAdb) {
    if (-not (Test-Path $adb)) {
        Fail "Check 7 (ADB install)" "adb not found at $adb"
    } else {
        $devLines = & $adb devices 2>&1
        $connected = @($devLines | Where-Object { $_ -match '^\S+\s+device$' })
        if ($connected.Count -eq 0) {
            Write-Host "[SKIP] Check 7 (ADB install) - no connected device" -ForegroundColor Yellow
        } else {
            $adbOut = & $adb install -r $ApkPath 2>&1 | Out-String
            $adbExit = $LASTEXITCODE
            if ($adbExit -ne 0) {
                Fail "Check 7 (ADB install)" "adb install -r failed (exit $adbExit): $($adbOut.Trim())"
            } else {
                Pass "Check 7 (ADB install)" "Installed cleanly on $($connected.Count) device check"
            }
        }
    }
}

if ($failures -gt 0) {
    Write-Host ""
    Write-Host "APK verification FAILED with $failures error(s)." -ForegroundColor Red
    exit 1
}

Write-Host ""
Write-Host "APK verification PASSED." -ForegroundColor Green
exit 0
