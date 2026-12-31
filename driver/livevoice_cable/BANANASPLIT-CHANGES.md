# LiveVoice Virtual Cables — provenance and changes

This driver is a LiveVoice-specific fork of **Splitter**
(<https://github.com/LudaLunizz/Splitter>, MIT licence, see `LICENSE`) —
the BananaSplit virtual-cable driver — which is itself derived from
Microsoft's **SimpleAudioSample** driver from the Windows Driver Kit
samples (MS-PL, see `LICENSE-MS-PL.txt`). Everything upstream under
`driver/livevoice_cable_upstream/` is kept unmodified for comparison and
licence audit.

## What changed for LiveVoice

- **Two cables instead of sixteen.** `LIVEVOICE_CABLE_COUNT` is 2 (bus A and
  bus B); the minipair, topology and wave tables only contain cables 1 and 2.
  `CABLE_RING_COUNT` is 2 as well.
- **Endpoint names:** bus A's playback device is `LiveVoice A Input`, its
  recording device `LiveVoice A`; bus B is `LiveVoice B Input` / `LiveVoice B`.
  (LiveVoice plays its translation into `LiveVoice A Input` and an app picks
  `LiveVoice A` as its microphone; an app plays into `LiveVoice B Input` and
  LiveVoice records `LiveVoice B` to translate.)
- **New GUIDs everywhere:** device name (`NAME_SIMPLE_AUDIO_SAMPLE`), product
  id (`PID_LIVEVOICE`), and the four endpoint name GUIDs in
  `Source/Inc/endpoints.h` + `Source/Inc/definitions.h`, kept in sync with
  the new `*NameGUID` strings in `Source/Main/LiveVoice.inx`.
- **New hardware id and INF:** `ROOT\LiveVoice`, binary `livevoice.sys`,
  catalog `livevoice.cat`, service `LiveVoice`. The INF only declares the
  four endpoints above.
- **Build/install renamed:** `driver/LiveVoice.sln`, `LiveVoice.inx/.rc`,
  `build.ps1` output `livevoice-<version>-windows-x64`, installer scripts
  under `install/` (installs `ROOT\LiveVoice`, device name
  `LiveVoice Virtual Cables`).
- Identifiers `SPLITTER_*` were renamed to `LIVEVOICE_*`. Attribution
  comments ("Derived from Splitter / SimpleAudioSample") are kept.

## Tests

- `tests/cablerule_test.cpp` (ring-buffer / format conversion) still applies;
  it asserts `CABLE_RING_COUNT == 2`.
- `tests/clang_check.sh` type-checks the sources against the WDK/SDK headers
  (needs zig + unzipped NuGet packages).
- Upstream's `tests/install_scripts_test.ps1` was dropped: it encodes upstream
  `install.ps1`'s contract (the pre-release 0.1.0 legacy device name and the
  BananaSplit provider), which LiveVoice's installer does not have. It remains
  available in `../livevoice_cable_upstream/windows/tests/` for reference.

## Versioning

`VERSION` must match the DriverVer in `LiveVoice.inx`, the version resource
in `LiveVoice.rc` and `<TimeStamp>` in `driver/Directory.Build.props`
(`build.ps1` checks all four).

## Signing

Upstream builds are test-signed only (load in Windows test-signing mode with
Secure Boot off). A release build needs a Microsoft attestation/WHQL
signature via the Hardware Dev Center; see `README.md`.
