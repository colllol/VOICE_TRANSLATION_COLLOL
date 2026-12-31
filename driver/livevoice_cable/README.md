# LiveVoice Virtual Cables

Two virtual audio cables for Windows, built for the **LiveVoice**
voice-translation app: a *bus A* that carries LiveVoice's translated voice
into the app you are talking to, and a *bus B* that carries that app's voice
into LiveVoice for translation.

```
cable A:  LiveVoice plays into "LiveVoice A Input"  ->  an app records "LiveVoice A" as its microphone
cable B:  an app plays into "LiveVoice B Input"     ->  LiveVoice records "LiveVoice B"
```

Each cable is a playback device and a recording device joined by a ring
buffer running at 48 kHz stereo. Each half can be set to 16-bit, 24-bit or
32-bit float in Windows' sound settings (Properties > Advanced); the halves
of one cable may differ.

This driver is derived from [Splitter](https://github.com/LudaLunizz/Splitter)
by LudaLunizz (MIT licence, see `LICENSE`) / the BananaSplit virtual-cable
driver, itself derived from Microsoft's **SimpleAudioSample** driver from
the Windows Driver Kit samples (MS-PL, see `LICENSE-MS-PL.txt`). The
endpoint count is reduced to LiveVoice's two buses, the names and GUIDs are
LiveVoice's own, and the INF builds one device, `ROOT\LiveVoice`.

## Requirements

- Windows 10 version 2004 (build 19041) or later, x64 only (not ARM).
- To build: Visual Studio 2022 or later with the C++ desktop workload and
  the Spectre-mitigated libraries, and `nuget.exe`. The WDK/SDK come from
  NuGet (`driver/packages.config`), so no separate WDK install is needed.
- To load a *test-signed* build (what `build.ps1` makes by default):
  Windows test-signing mode on and Secure Boot off. A normal release needs
  a Microsoft attestation/WHQL signature from the Hardware Dev Center.

## Build

```powershell
pwsh -File build.ps1            # test-signed package in dist/
pwsh -File build.ps1 -NoTestSign
```

`build.ps1` restores the WDK/SDK NuGet packages, builds
`driver/LiveVoice.sln` (Release x64), runs InfVerif, signs with a test
certificate (or `-CertificatePfx`), and zips the package in `dist/`.
The versions in `VERSION`, the INF `DriverVer`, `LiveVoice.rc` and
`driver/Directory.Build.props` must match (the build checks).

## Install

Run `install\install.cmd` (asks for administrator rights). A test-signed
package needs test-signing mode on; the installer then trusts the test
certificate on the PC and lists the four endpoints. `install\uninstall.cmd`
removes the device, the driver package and the test certificate.

## Endpoints

| name | kind | purpose |
|---|---|---|
| `LiveVoice A Input` | playback | LiveVoice plays the translation here |
| `LiveVoice A` | recording | apps pick it as a microphone |
| `LiveVoice B Input` | playback | apps play here |
| `LiveVoice B` | recording | LiveVoice records here (bus B input) |

## Licence

MIT (`LICENSE`), with the Microsoft SimpleAudioSample parts under MS-PL
(`LICENSE-MS-PL.txt`). Upstream attribution is kept in the source headers
and in `BANANASPLIT-CHANGES.md`.
