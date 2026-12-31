<#
.SYNOPSIS
    Builds the LiveVoice Virtual Cables driver and its install package (a zip).

.DESCRIPTION
    Needs Visual Studio 2022 or later with the C++ desktop workload and the
    Spectre-mitigated libraries, and nuget.exe. The Windows Driver Kit comes
    from NuGet (driver/packages.config); no WDK install is needed.

      1. restores the WDK/SDK NuGet packages,
      2. builds driver/LiveVoice.sln (Release, x64), unsigned,
      3. runs InfVerif on livevoice.inf,
      4. signs the catalog and the driver with a test certificate (a new
         self-signed one, or -CertificatePfx), unless -NoTestSign,
      5. puts driver, installer scripts, licences and the certificate in
         dist/livevoice-<version>-windows-x64/ and zips it.

    A test-signed driver loads only on a PC in test-signing mode; see
    README.md ("Signing"). A Microsoft-signed build replaces the files in
    driver/ of the package and drops the certificate.

.EXAMPLE
    pwsh -File build.ps1
#>
[CmdletBinding()]
param(
    [string] $CertificatePfx,
    [string] $CertificatePassword,
    [switch] $NoTestSign
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$here = $PSScriptRoot
$driverDir = Join-Path $here 'driver'
$version = (Get-Content (Join-Path $here 'VERSION') -Raw).Trim()
if ($version -notmatch '^\d+\.\d+\.\d+$') { throw "VERSION must be x.y.z, not '$version'" }

function Find-Tool([string] $name, [string] $under) {
    # Prefer x64 host tools; some (Inf2Cat) only come as x86.
    $hit = Get-ChildItem -Path $under -Recurse -Filter $name -ErrorAction SilentlyContinue |
        Sort-Object @{ Expression = { $_.FullName -match '\\(x64|amd64)\\' }; Descending = $true },
                    @{ Expression = { $_.FullName }; Descending = $true } |
        Select-Object -First 1
    if (-not $hit) { throw "$name not found under $under" }
    return $hit.FullName
}

# 1. WDK and SDK from NuGet
Push-Location $driverDir
try {
    & nuget restore packages.config -PackagesDirectory packages -NonInteractive
    if ($LASTEXITCODE -ne 0) { throw "nuget restore failed ($LASTEXITCODE)" }
} finally { Pop-Location }
$packages = Join-Path $driverDir 'packages'

# The WDK targets start stampinf (and other WDK tools) by name, so put the
# NuGet package's tool folder on PATH. Prefer the x64 host tools.
$stampinf = Get-ChildItem -Path $packages -Recurse -Filter 'stampinf.exe' -ErrorAction SilentlyContinue |
    Sort-Object @{ Expression = { $_.FullName -match '\\x64\\' }; Descending = $true }, FullName |
    Select-Object -First 1
if (-not $stampinf) { throw "stampinf.exe is not in the WDK NuGet packages under $packages" }
Write-Host "WDK tools: $($stampinf.Directory.FullName)"
$env:PATH = "$($stampinf.Directory.FullName);$env:PATH"

# Driver versions must match everywhere they are written.
$inx = Get-Content (Join-Path $driverDir 'Source\Main\LiveVoice.inx') -Raw
$rc = Get-Content (Join-Path $driverDir 'Source\Main\LiveVoice.rc') -Raw
$props = Get-Content (Join-Path $driverDir 'Directory.Build.props') -Raw
$v4 = "$version.0"
if ($inx -notmatch "DriverVer\s*=\s*[\d/]+,$([regex]::Escape($v4))") { throw "LiveVoice.inx DriverVer is not $v4" }
if ($rc -notmatch "LIVEVOICE_VERSION_STR\s+""$([regex]::Escape($v4))""") { throw "LiveVoice.rc is not $v4" }
# FILEVERSION and PRODUCTVERSION come from the binary define, which is its own
# line: a bump that forgot it would sign a livevoice.sys with two versions.
$vbin = $v4.Replace('.', ',')
if ($rc -notmatch "LIVEVOICE_VERSION_BIN\s+$([regex]::Escape($vbin))\s*($|\r|\n)") { throw "LiveVoice.rc LIVEVOICE_VERSION_BIN is not $vbin" }
if ($props -notmatch "<TimeStamp>$([regex]::Escape($v4))</TimeStamp>") { throw "Directory.Build.props TimeStamp is not $v4" }

# 2. Build
$logs = Join-Path $here 'dist\logs'
New-Item -ItemType Directory -Path $logs -Force | Out-Null
$errLog = Join-Path $logs 'msbuild-errors.log'
$warnLog = Join-Path $logs 'msbuild-warnings.log'
$msbuildArgs = @(
    (Join-Path $driverDir 'LiveVoice.sln'),
    '-t:rebuild', '-m',
    '-p:Configuration=Release', '-p:Platform=x64',
    '-p:SignMode=Off',
    '-warnaserror', '-nologo', '-clp:Verbosity=minimal',
    "-flp1:errorsonly;logfile=$errLog", "-flp2:warningsonly;logfile=$warnLog"
)
& msbuild @msbuildArgs
if ($LASTEXITCODE -ne 0) {
    # In CI, each error becomes an annotation (the raw log may not be
    # readable from where the run is followed).
    if ($env:GITHUB_ACTIONS) {
        foreach ($f in $errLog, $warnLog) {
            if (Test-Path $f) {
                Get-Content $f | Where-Object { $_.Trim() } | Select-Object -Unique -First 25 |
                    ForEach-Object { Write-Output "::error::$($_.Trim())" }
            }
        }
    }
    throw "msbuild failed ($LASTEXITCODE)"
}

$inf = Get-ChildItem -Path $driverDir -Recurse -Filter 'livevoice.inf' |
    Where-Object { $_.FullName -match '\\Release\\' -and $_.FullName -notmatch '\\packages\\' } |
    Sort-Object { $_.FullName -match '\\package\\' } -Descending | Select-Object -First 1
if (-not $inf) { throw 'the build made no livevoice.inf' }
$built = $inf.Directory.FullName
$sys = Join-Path $built 'livevoice.sys'
if (-not (Test-Path $sys)) {
    $s = Get-ChildItem -Path $driverDir -Recurse -Filter 'livevoice.sys' |
        Where-Object { $_.FullName -match '\\Release\\' } | Select-Object -First 1
    if (-not $s) { throw 'the build made no livevoice.sys' }
    $sys = $s.FullName
}
Write-Host "Built: $($inf.FullName)"
Write-Host "Built: $sys"
Get-Content $inf.FullName | Select-String -Pattern '^\s*DriverVer' | ForEach-Object { Write-Host "  $_" }
# What stampinf made of the .inx must still say this version.
if (-not (Get-Content $inf.FullName | Select-String -Pattern "^\s*DriverVer\s*=\s*[\d/]+,$([regex]::Escape($v4))(?![\d.])" -Quiet)) {
    throw "the built livevoice.inf's DriverVer is not $v4"
}

# 3. InfVerif (the same checks the Hardware Dev Center runs for desktop
#    drivers, /w = Windows Driver requirements).
$infverif = Find-Tool 'infverif.exe' $packages
& $infverif /v /w $inf.FullName
if ($LASTEXITCODE -ne 0) { throw "InfVerif failed ($LASTEXITCODE)" }

# 5 (layout first, signing works on the copies).
$name = "livevoice-$version-windows-x64"
$dist = Join-Path $here 'dist'
$out = Join-Path $dist $name
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Path (Join-Path $out 'driver') -Force | Out-Null
Copy-Item $inf.FullName, $sys (Join-Path $out 'driver')

# Catalog for exactly these two files. Inf2Cat is in the WDK NuGet package
# or, failing that, in an installed Windows Kit.
$drvOut = Join-Path $out 'driver'
$kits = Join-Path ${env:ProgramFiles(x86)} 'Windows Kits\10\bin'
$inf2cat = $null
foreach ($root in $packages, $kits) {
    if (-not $inf2cat -and (Test-Path $root)) {
        try { $inf2cat = Find-Tool 'inf2cat.exe' $root } catch { }
    }
}
if (-not $inf2cat) { throw "inf2cat.exe not found under $packages or $kits" }
Write-Host "Inf2Cat: $inf2cat"
& $inf2cat "/driver:$drvOut" '/os:10_VB_X64,10_CO_X64,10_NI_X64' /uselocaltime
if ($LASTEXITCODE -ne 0) { throw "Inf2Cat failed ($LASTEXITCODE)" }
if (-not (Test-Path (Join-Path $out 'driver\livevoice.cat'))) { throw 'Inf2Cat made no livevoice.cat' }

# 4. Test signing
if (-not $NoTestSign) {
    $signtool = $null
    foreach ($root in $packages, $kits) {
        if (-not $signtool -and (Test-Path $root)) {
            try { $signtool = Find-Tool 'signtool.exe' $root } catch { }
        }
    }
    if (-not $signtool) { throw "signtool.exe not found under $packages or $kits" }
    # The certificate is in the user's store only while signing, and leaves
    # it with its private key (-DeleteKey), also when signing fails:
    # install.ps1 makes every test PC trust this certificate, so a key left
    # on the build PC could sign drivers those PCs would load. Removing the
    # certificate alone left the key behind. A -CertificatePfx that was in
    # the store before stays there.
    $cert = $null
    $keep = $false
    try {
        if ($CertificatePfx) {
            # A PFX without a password has an empty one: an empty string can't go
            # into ConvertTo-SecureString (it stops with a message about an
            # empty argument that doesn't say what to do).
            $sec = if ($CertificatePassword) { ConvertTo-SecureString -String $CertificatePassword -AsPlainText -Force }
                   else { New-Object Security.SecureString }
            $tp = @((Get-PfxData -FilePath $CertificatePfx -Password $sec).EndEntityCertificates)[0].Thumbprint
            $keep = [bool]$tp -and (Test-Path "Cert:\CurrentUser\My\$tp")
            $cert = Import-PfxCertificate -FilePath $CertificatePfx -Password $sec -CertStoreLocation Cert:\CurrentUser\My |
                Where-Object { $_.HasPrivateKey } | Select-Object -First 1
            if (-not $cert) { throw "$CertificatePfx holds no certificate with a private key" }
        } else {
            # Not exportable: nothing needs the key outside this build.
            $cert = New-SelfSignedCertificate -Type CodeSigningCert -Subject 'CN=LiveVoice test signing' `
                -CertStoreLocation Cert:\CurrentUser\My -KeyUsage DigitalSignature -KeyExportPolicy NonExportable `
                -NotAfter (Get-Date).AddYears(3)
        }
        foreach ($f in 'livevoice.sys', 'livevoice.cat') {
            & $signtool sign /fd sha256 /sha1 $cert.Thumbprint /s My (Join-Path $out "driver\$f")
            if ($LASTEXITCODE -ne 0) { throw "signtool failed on $f ($LASTEXITCODE)" }
        }
        Export-Certificate -Cert $cert -FilePath (Join-Path $out 'livevoice-test.cer') -Type CERT | Out-Null
    } finally {
        if ($cert -and -not $keep) {
            Remove-Item "Cert:\CurrentUser\My\$($cert.Thumbprint)" -DeleteKey
        }
    }
}

# Installer, licences, read-me
Copy-Item (Join-Path $here 'install\*') $out
Copy-Item (Join-Path $here 'LICENSE') (Join-Path $out 'LICENSE.txt')
Copy-Item (Join-Path $here 'LICENSE-MS-PL.txt') $out
(Get-Content (Join-Path $here 'install\README.txt') -Raw).Replace('@VERSION@', $version) |
    Set-Content -Path (Join-Path $out 'README.txt') -Encoding utf8

$zip = Join-Path $dist "$name.zip"
if (Test-Path $zip) { Remove-Item $zip -Force }
Compress-Archive -Path $out -DestinationPath $zip
Write-Host "Package: $zip"
Get-ChildItem $out -Recurse | ForEach-Object { Write-Host "  $($_.FullName.Substring($out.Length + 1))" }

# In CI, the package's contents and driver version as notices, so they can
# be checked from the run's summary.
# The runner doesn't trust the test certificate (install.ps1 makes a PC
# trust it), so the catalog's status there is UnknownError; the message
# says why.
if ($env:GITHUB_ACTIONS) {
    $files = (Get-ChildItem $out -Recurse -File | ForEach-Object {
        "$($_.FullName.Substring($out.Length + 1)) ($($_.Length) B)" }) -join ', '
    Write-Output "::notice::LiveVoice package $name.zip: $files"
    $drv = Get-Content (Join-Path $out 'driver\livevoice.inf') | Select-String -Pattern '^\s*DriverVer' | Select-Object -First 1
    $sig = Get-AuthenticodeSignature (Join-Path $out 'driver\livevoice.cat')
    # An unsigned catalog (-NoTestSign) has no signer, and strict mode doesn't
    # allow the property of nothing.
    $signer = if ($sig.SignerCertificate) { $sig.SignerCertificate.Subject } else { 'nobody (unsigned)' }
    Write-Output "::notice::livevoice.inf $($drv.Line.Trim()); livevoice.cat signature: $($sig.Status) by $signer ($($sig.StatusMessage))"
}
