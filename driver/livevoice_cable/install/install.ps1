<#
.SYNOPSIS
    Installs (or updates) LiveVoice Virtual Cables: two virtual cables
    (bus A and bus B) for the LiveVoice voice-translation app.

.DESCRIPTION
    Run install.cmd, which asks for administrator rights and runs this.

    LiveVoice Virtual Cables is one virtual device ("LiveVoice Virtual
    Cables", hardware id ROOT\LiveVoice) with two cables:
      - cable A: a playback device "LiveVoice A Input" that LiveVoice
        plays into, and a recording device "LiveVoice A" that an app uses
        as its microphone;
      - cable B: a playback device "LiveVoice B Input" that an app plays
        into, and a recording device "LiveVoice B" that LiveVoice records.

    This script:
      - checks Windows (10 version 2004 or later, 64-bit, not ARM);
      - for a test-signed package (livevoice-test.cer next to this script):
        checks that test signing is on and trusts the certificate on this PC;
      - adds the driver to the driver store and creates the device, or
        updates the driver if it is already installed;
      - lists the cables Windows now shows.

    It changes nothing else: no boot settings, no default devices.
#>
[CmdletBinding()]
param(
    # Install a test-signed package even though test signing looks off
    # (Windows will then refuse to start the driver).
    [switch] $Force
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$here = $PSScriptRoot
$inf = Join-Path $here 'driver\livevoice.inf'
$hwid = 'ROOT\LiveVoice'

function Fail([string] $text) {
    Write-Host ''
    Write-Host $text -ForegroundColor Red
    exit 1
}

# A registry value, or $null if it isn't there. (Get-ItemProperty ...).Name
# would stop the script instead: strict mode doesn't allow a property of
# nothing.
function Get-RegistryValue([string] $path, [string] $name) {
    try { (Get-ItemProperty -Path $path -Name $name -ErrorAction Stop).$name } catch { $null }
}

# --- checks ----------------------------------------------------------------
$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Fail 'Run install.cmd (it asks for administrator rights).'
}
# The PC's own processor, not this PowerShell's: an emulated x64 PowerShell
# on an ARM PC reports AMD64 in its environment, but this registry value
# stays ARM64. Is64BitOperatingSystem is true on ARM64 Windows too.
$arch = Get-RegistryValue 'HKLM:\SYSTEM\CurrentControlSet\Control\Session Manager\Environment' 'PROCESSOR_ARCHITECTURE'
if (-not $arch) { $arch = $env:PROCESSOR_ARCHITECTURE }
if ("$arch" -match 'ARM') {
    Fail (@(
        "This PC has an ARM processor ($arch). LiveVoice's driver is built for x64 PCs only,",
        'and Windows on ARM can''t load an x64 driver, so LiveVoice Virtual Cables can''t run on this PC.',
        'Nothing was changed.'
    ) -join [Environment]::NewLine)
}
if (-not [Environment]::Is64BitOperatingSystem) { Fail 'LiveVoice Virtual Cables needs 64-bit Windows.' }
$build = [Environment]::OSVersion.Version.Build
if ($build -lt 19041) { Fail "LiveVoice Virtual Cables needs Windows 10 version 2004 (build 19041) or later; this is build $build." }
if (-not (Test-Path $inf)) { Fail "driver\livevoice.inf is missing next to this script." }

# Audio endpoints whose name matches, without the ones Windows remembers but
# that are no longer there (Present is False: their device was removed, and
# Device Manager shows them greyed out). Those stay listed after an
# uninstall, and counting them, 0.1.0's ghosts sent the user back to
# uninstall.cmd for good, which can't remove them.
function Get-PresentEndpoints([string] $pattern) {
    @(Get-CimInstance Win32_PnPEntity -Filter "PNPClass = 'AudioEndpoint'" | Where-Object {
        $present = $_.PSObject.Properties['Present']
        $_.Name -match $pattern -and -not ($present -and $present.Value -eq $false)
    })
}

function Get-LiveVoiceDevices {
    @(Get-CimInstance Win32_PnPEntity | Where-Object { $_.HardwareID -contains $hwid })
}

# @() here, not only inside the function: PowerShell unrolls what a function
# returns, so one device would come back as a single object and none as
# $null, and with strict mode on, Windows PowerShell 5.1 can't take .Count
# of a single object.
$existing = @(Get-LiveVoiceDevices)

# The driver gives its cables to one device only (a second one would share
# them); any other fails to start with code 10. So more than one is a
# mistake, made by hand: start again with one.
if ($existing.Count -gt 1) {
    Fail (@(
        "There are $($existing.Count) LiveVoice devices on this PC; LiveVoice works with one:",
        '  1. run uninstall.cmd from this folder (it removes all of them);',
        '  2. restart the PC if it asks for that;',
        '  3. run install.cmd again, which creates one.',
        'Nothing was changed.'
    ) -join [Environment]::NewLine)
}

# The setup functions, compiled before anything is changed: where PowerShell
# may not compile code (Constrained Language Mode under AppLocker or WDAC)
# this fails with nothing done, instead of after the certificate is trusted.
try {
Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Runtime.InteropServices;

public static class LiveVoiceSetup
{
    [StructLayout(LayoutKind.Sequential)]
    struct SP_DEVINFO_DATA
    {
        public uint cbSize;
        public Guid ClassGuid;
        public uint DevInst;
        public IntPtr Reserved;
    }

    const uint DICD_GENERATE_ID = 0x1;
    const uint SPDRP_HARDWAREID = 0x1;
    const uint DIF_REGISTERDEVICE = 0x19;
    const uint DIF_REMOVE = 0x5;
    const uint INSTALLFLAG_FORCE = 0x1;
    static readonly IntPtr INVALID_HANDLE_VALUE = new IntPtr(-1);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern IntPtr SetupDiCreateDeviceInfoList(ref Guid classGuid, IntPtr hwndParent);

    [DllImport("setupapi.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    static extern bool SetupDiCreateDeviceInfoW(IntPtr set, string deviceName, ref Guid classGuid,
        string description, IntPtr hwndParent, uint flags, ref SP_DEVINFO_DATA data);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiSetDeviceRegistryPropertyW(IntPtr set, ref SP_DEVINFO_DATA data,
        uint property, byte[] buffer, uint size);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiCallClassInstaller(uint function, IntPtr set, ref SP_DEVINFO_DATA data);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiDestroyDeviceInfoList(IntPtr set);

    [DllImport("newdev.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    static extern bool UpdateDriverForPlugAndPlayDevicesW(IntPtr hwndParent, string hardwareId,
        string fullInfPath, uint flags, out bool rebootRequired);

    // Media class: {4d36e96c-e325-11ce-bfc1-08002be10318}
    static Guid MediaClass = new Guid("4d36e96c-e325-11ce-bfc1-08002be10318");

    // Creates the root-enumerated device (what "devcon install" does) and
    // installs the driver on it. If installing fails, the new device is
    // removed again, so no driverless device is left behind.
    public static bool CreateAndInstall(string hardwareId, string infPath)
    {
        Guid cls = MediaClass;
        IntPtr set = SetupDiCreateDeviceInfoList(ref cls, IntPtr.Zero);
        if (set == INVALID_HANDLE_VALUE) throw new Win32Exception();
        try
        {
            SP_DEVINFO_DATA data = new SP_DEVINFO_DATA();
            data.cbSize = (uint)Marshal.SizeOf(typeof(SP_DEVINFO_DATA));
            if (!SetupDiCreateDeviceInfoW(set, "MEDIA", ref cls, null, IntPtr.Zero, DICD_GENERATE_ID, ref data))
                throw new Win32Exception();
            byte[] ids = System.Text.Encoding.Unicode.GetBytes(hardwareId + "\0\0");
            if (!SetupDiSetDeviceRegistryPropertyW(set, ref data, SPDRP_HARDWAREID, ids, (uint)ids.Length))
                throw new Win32Exception();
            if (!SetupDiCallClassInstaller(DIF_REGISTERDEVICE, set, ref data))
                throw new Win32Exception();
            bool reboot;
            if (!UpdateDriverForPlugAndPlayDevicesW(IntPtr.Zero, hardwareId, infPath, INSTALLFLAG_FORCE, out reboot))
            {
                int err = Marshal.GetLastWin32Error();
                SetupDiCallClassInstaller(DIF_REMOVE, set, ref data);
                throw new Win32Exception(err);
            }
            return reboot;
        }
        finally
        {
            SetupDiDestroyDeviceInfoList(set);
        }
    }

    // Puts the driver from infPath on the existing device(s).
    public static bool Update(string hardwareId, string infPath)
    {
        bool reboot;
        if (!UpdateDriverForPlugAndPlayDevicesW(IntPtr.Zero, hardwareId, infPath, INSTALLFLAG_FORCE, out reboot))
            throw new Win32Exception();
        return reboot;
    }
}
'@
} catch {
    Fail ('PowerShell could not load the setup code (' + $_.Exception.Message + ').' +
        [Environment]::NewLine + 'Is PowerShell locked down on this PC (AppLocker, WDAC)? Nothing was changed.')
}

# Takes back the certificate trust this run added (a certificate that was
# trusted before stays).
function Undo-CertTrust {
    foreach ($store in $script:certAdded) {
        try { Remove-Item "Cert:\LocalMachine\$store\$script:certThumbprint" } catch { }
    }
    if ($script:certAdded) { Write-Host 'The test certificate is no longer trusted on this PC.' }
}

$cer = Join-Path $here 'livevoice-test.cer'
$certAdded = @()    # the stores this run added the test certificate to
$certThumbprint = $null
if (Test-Path $cer) {
    # A test build: Windows loads it only in test-signing mode.
    # The options this boot started with (the same in every language,
    # unlike bcdedit's output): TESTSIGNING is there in test-signing mode.
    $start = Get-RegistryValue 'HKLM:\SYSTEM\CurrentControlSet\Control' 'SystemStartOptions'
    $testsigning = "$start" -match '\bTESTSIGNING\b'
    if (-not $testsigning -and -not $Force) {
        Fail (@(
            'This is a TEST build of LiveVoice Virtual Cables (signed with a test certificate, not by Microsoft).',
            'Windows only loads it in test-signing mode, which this PC is not in.',
            '',
            'To try it anyway (only on a PC you can do this on: it needs Secure Boot off,',
            'and some games'' anti-cheat refuse to run in test mode):',
            '  1. run, as administrator:  bcdedit /set testsigning on',
            '  2. restart the PC, then run install.cmd again.',
            'To leave test mode later: bcdedit /set testsigning off, and restart.',
            '',
            'Or wait for a Microsoft-signed release of LiveVoice Virtual Cables, or use VB-CABLE meanwhile.'
        ) -join [Environment]::NewLine)
    }
    Write-Host 'Trusting the LiveVoice test certificate on this PC...'
    $certThumbprint = (Get-PfxCertificate -FilePath $cer).Thumbprint
    # Each store is noted before its import, so that a failed import (the
    # second one, say) still takes back the first.
    try {
        foreach ($store in 'Root', 'TrustedPublisher') {
            if (-not (Test-Path "Cert:\LocalMachine\$store\$certThumbprint")) { $certAdded += $store }
            Import-Certificate -FilePath $cer -CertStoreLocation "Cert:\LocalMachine\$store" | Out-Null
        }
    } catch {
        $why = $_.Exception.Message
        Undo-CertTrust
        Fail ('Trusting the test certificate failed: ' + $why + [Environment]::NewLine + 'Nothing was installed.')
    }
}

# --- install ---------------------------------------------------------------

try {
    if ($existing.Count -gt 0) {
        Write-Host 'LiveVoice Virtual Cables is installed already: updating its driver...'
        $reboot = [LiveVoiceSetup]::Update($hwid, $inf)
    } else {
        Write-Host 'Installing LiveVoice Virtual Cables (bus A and bus B)...'
        $reboot = [LiveVoiceSetup]::CreateAndInstall($hwid, $inf)
    }
} catch {
    $why = $_.Exception.Message
    # Nothing was installed, so the PC shouldn't go on trusting the test
    # certificate either.
    Undo-CertTrust
    Fail ("Installing the driver failed: " + $why +
        [Environment]::NewLine + 'Details: C:\Windows\INF\setupapi.dev.log')
}

# --- report ----------------------------------------------------------------
Start-Sleep -Seconds 2
# Problem code 14 means a restart finishes the job, and so does any code
# while Windows asks for a restart (38 after an update: the old driver is
# still loaded). Any other code means Windows did not start the driver, and
# then no cables appear.
$dev = Get-LiveVoiceDevices | Select-Object -First 1
$problem = 0
if ($dev) { $problem = $dev.ConfigManagerErrorCode }
# Code 22: someone disabled the device (to turn the cables off, say). The
# driver is installed all the same; a restart wouldn't change that, and it
# isn't a failure. The device stays as it was left.
if ($problem -eq 22) {
    Write-Host ''
    Write-Host 'LiveVoice Virtual Cables is installed, but its device is disabled, so there are no cables.' -ForegroundColor Yellow
    Write-Host 'To turn the cables on: Device Manager > Sound, video and game controllers  > LiveVoice Virtual Cables > Enable device,'
    Write-Host "or, as administrator: pnputil /enable-device ""$($dev.PNPDeviceID)"""
    exit 0
}
if ($problem -eq 14 -or ($problem -ne 0 -and $reboot)) {
    $reboot = $true
} elseif ($problem -ne 0) {
    Write-Host ''
    Write-Host ("The driver is installed, but Windows did not start it (problem code {0}), so there are no cables." -f $problem) -ForegroundColor Red
    if ($problem -eq 52) {
        Write-Host 'Code 52: Windows does not accept the driver''s signature (test signing off?).' -ForegroundColor Yellow
    }
    Write-Host 'Details: Device Manager > Sound, video and game controllers > LiveVoice Virtual Cables, and C:\Windows\INF\setupapi.dev.log'
    exit 1
}

# Windows writes "(2- LiveVoice Virtual Cables)" for a second device.
$endpoints = @(Get-PresentEndpoints '\((\d+- )?LiveVoice Virtual Cables\)$' | Sort-Object Name)
Write-Host ''
if ($endpoints.Count -gt 0) {
    Write-Host 'LiveVoice cables:'
    foreach ($e in $endpoints) { Write-Host "  $($e.Name)" }
    Write-Host ''
    Write-Host 'In an app, choose "LiveVoice B Input" as its output to send it to LiveVoice,'
    Write-Host 'or "LiveVoice A" as its microphone to hear LiveVoice''s translated voice.'
} elseif ($reboot) {
    Write-Host 'LiveVoice Virtual Cables is installed; its cables appear after the restart.'
} else {
    Write-Host 'LiveVoice Virtual Cables is installed; its cables appear in the sound settings in a moment.'
}
if ($reboot) { Write-Host 'Windows asks for a restart to finish.' -ForegroundColor Yellow }
exit 0
