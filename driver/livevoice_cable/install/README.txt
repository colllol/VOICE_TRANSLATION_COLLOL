LiveVoice Virtual Cables @VERSION@ for Windows - two virtual cables for LiveVoice

LiveVoice Virtual Cables adds two virtual cables (bus A and bus B) to
Windows. Whatever an app plays into one side can be recorded from the other
side by another app; LiveVoice itself is not needed for the cables to work.
The four endpoints are named after LiveVoice's two buses:

  "LiveVoice A Input"   a playback device. LiveVoice plays the translated
                        voice into it; an app that selects "LiveVoice A"
                        as its microphone hears the translation.
  "LiveVoice A"         a recording device. Choose it as an app's microphone
                        to send the translated voice to that app.

  "LiveVoice B Input"   a playback device. Choose it as an app's output to
                        send the app's audio to LiveVoice.
  "LiveVoice B"         a recording device. LiveVoice records it as the
                        app's voice to translate.

Both halves of a cable run at 48 kHz stereo. Each half can be set to
16-bit, 24-bit or 32-bit float in Windows' sound settings (Properties >
Advanced); the halves of one cable may differ.

Requirements: Windows 10 version 2004 (build 19041) or later, x64 only,
not ARM.

THIS IS A TEST BUILD unless this folder has no livevoice-test.cer file. A
test-signed driver loads only when Windows test-signing mode is on
(bcdedit /set testsigning on, then restart; it also requires Secure Boot
off). For a normal release, the driver must be signed through the Microsoft
Hardware Dev Center (attestation / WHQL).

Install: double-click install.cmd (asks for administrator rights).
Uninstall: double-click uninstall.cmd (asks for administrator rights).

Licences: LICENSE.txt (MIT, see source attribution below) and
LICENSE-MS-PL.txt (Microsoft SimpleAudioSample, MS-PL).
Source derived from Splitter by LudaLunizz (MIT,
https://github.com/LudaLunizz/Splitter) / BananaSplit virtual cables,
itself derived from Microsoft's SimpleAudioSample.
